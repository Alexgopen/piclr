package piclr;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/** Prioritized image and preview pipelines with independent bounded caches. */
final class ImagePreloader implements AutoCloseable {
    record Loaded(BufferedImage image, BufferedImage preview, String sha256, long bytes, int orientation) {}
    record DisplayPreview(BufferedImage image, int orientation, int width, int height) {}

    private static final int LOOK_AHEAD = 24;
    private static final int KEEP_PREVIOUS = 2;
    private static final int PREVIEW_AHEAD = 64;
    private static final int PREVIEW_BEHIND = 12;
    private static final long MAX_THUMBNAIL_CACHE_BYTES = 2L * 1024 * 1024;

    private final Object lock = new Object();
    private final AtomicLong sequence = new AtomicLong();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0L, TimeUnit.MILLISECONDS,
            new PriorityBlockingQueue<>());
    private final ThreadPoolExecutor previewWorkers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
            new PriorityBlockingQueue<>());
    private final Map<String, LoadTask> tasks = new HashMap<>();
    private final Map<String, ImageCatalog.ImageRecord> imagesById = new HashMap<>();
    private final LinkedHashMap<String, Loaded> cache = new LinkedHashMap<>(32, .75f, true);
    private final Map<String, PreviewTask> previewTasks = new HashMap<>();
    private final LinkedHashMap<String, DisplayPreview> displayPreviews = new LinkedHashMap<>(32, .75f, true);
    private final LinkedHashMap<String, BufferedImage> thumbnails = new LinkedHashMap<>(96, .75f, true);
    private Set<String> wantedDisplayPreviews = Set.of();
    private Set<String> wantedThumbnails = Set.of();
    private final Set<String> previewFailures = new HashSet<>();
    private long cachedBytes;
    private long thumbnailBytes;
    private Path source;
    private ImageCatalog.Identity sourceIdentity;
    private List<ImageCatalog.ImageRecord> images = List.of();
    private String currentId;
    private String nextId;
    private long generation;
    private final BiConsumer<String, String> completion;

    ImagePreloader(BiConsumer<String, String> completion) {
        this.completion = completion;
        workers.setThreadFactory(runnable -> daemon(runnable, "piclr-image-loader"));
        previewWorkers.setThreadFactory(runnable -> daemon(runnable, "piclr-preview-loader"));
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    void update(Path newSource, ImageCatalog.Identity identity,
                List<ImageCatalog.ImageRecord> newImages, int index) {
        synchronized (lock) {
            boolean sourceChanged = !java.util.Objects.equals(source, newSource) || sourceIdentity != identity;
            if (sourceChanged) {
                generation++;
                for (LoadTask task : new ArrayList<>(tasks.values())) {
                    task.cancel(true);
                    workers.remove(task);
                }
                for (PreviewTask task : new ArrayList<>(previewTasks.values())) {
                    task.cancel(true);
                    previewWorkers.remove(task);
                }
                tasks.clear();
                previewTasks.clear();
                cache.clear();
                displayPreviews.clear();
                thumbnails.clear();
                cachedBytes = 0;
                thumbnailBytes = 0;
                wantedDisplayPreviews = Set.of();
                wantedThumbnails = Set.of();
                previewFailures.clear();
                source = newSource;
                sourceIdentity = identity;
            }
            if (sourceChanged || images.size() != newImages.size()) {
                images = newImages;
                imagesById.clear();
                for (ImageCatalog.ImageRecord image : images) imagesById.put(image.id, image);
            }
            if (index < 0 || images.isEmpty()) {
                currentId = null;
                nextId = null;
                cancelDistant(Set.of());
                updatePreviewWindow(-1);
                trimCache();
                return;
            }

            int anchor = Math.min(index, images.size() - 1);
            updatePreviewWindow(anchor);
            if (index >= images.size()) {
                currentId = null;
                nextId = null;
                cancelDistant(Set.of());
                trimCache();
                return;
            }

            currentId = images.get(index).id;
            nextId = index + 1 < images.size() ? images.get(index + 1).id : null;
            Map<String, Integer> wanted = new LinkedHashMap<>();
            wanted.put(currentId, 0);
            for (int distance = 1; distance <= LOOK_AHEAD; distance++) {
                int next = index + distance;
                if (next < images.size()) wanted.put(images.get(next).id, distance);
            }
            for (int distance = 1; distance <= KEEP_PREVIOUS; distance++) {
                int previous = index - distance;
                if (previous >= 0) wanted.put(images.get(previous).id, 20 + distance);
            }
            cancelDistant(wanted.keySet());
            for (Map.Entry<String, Integer> entry : wanted.entrySet()) {
                if (cache.containsKey(entry.getKey()) || tasks.containsKey(entry.getKey())) continue;
                ImageCatalog.ImageRecord record = find(entry.getKey());
                if (record == null) continue;
                LoadTask task = new LoadTask(record, entry.getValue(), sequence.getAndIncrement(), source,
                        sourceIdentity, generation);
                tasks.put(record.id, task);
                workers.execute(task);
            }
            trimCache();
        }
    }

    private void updatePreviewWindow(int index) {
        if (index < 0 || images.isEmpty() || source == null) {
            wantedDisplayPreviews = Set.of();
            wantedThumbnails = Set.of();
            cancelDistantPreviews(Set.of());
            displayPreviews.clear();
            thumbnails.clear();
            thumbnailBytes = 0;
            cachedBytes = cache.values().stream().mapToLong(loaded -> loaded.bytes).sum();
            return;
        }

        int displayFirst = Math.max(0, index - KEEP_PREVIOUS);
        int displayLast = Math.min(images.size() - 1, index + LOOK_AHEAD);
        Set<String> displayIds = new HashSet<>();
        for (int itemIndex = displayFirst; itemIndex <= displayLast; itemIndex++) {
            displayIds.add(images.get(itemIndex).id);
        }
        wantedDisplayPreviews = Set.copyOf(displayIds);

        int thumbnailFirst = Math.max(0, index - PREVIEW_BEHIND);
        int thumbnailLast = Math.min(images.size() - 1, index + PREVIEW_AHEAD);
        Map<String, Integer> wanted = new LinkedHashMap<>();
        for (int itemIndex = thumbnailFirst; itemIndex <= thumbnailLast; itemIndex++) {
            wanted.put(images.get(itemIndex).id, Math.abs(itemIndex - index));
        }
        wantedThumbnails = Set.copyOf(wanted.keySet());
        cancelDistantPreviews(wantedThumbnails);

        var displayIterator = displayPreviews.entrySet().iterator();
        while (displayIterator.hasNext()) {
            Map.Entry<String, DisplayPreview> entry = displayIterator.next();
            if (!wantedDisplayPreviews.contains(entry.getKey()) || cache.containsKey(entry.getKey())) {
                cachedBytes -= displayBytes(entry.getValue().image());
                displayIterator.remove();
            }
        }
        var thumbnailIterator = thumbnails.entrySet().iterator();
        while (thumbnailIterator.hasNext()) {
            Map.Entry<String, BufferedImage> entry = thumbnailIterator.next();
            if (!wantedThumbnails.contains(entry.getKey())) {
                thumbnailBytes -= imageBytes(entry.getValue());
                thumbnailIterator.remove();
            }
        }

        for (Map.Entry<String, Integer> entry : wanted.entrySet()) {
            boolean needsDisplay = wantedDisplayPreviews.contains(entry.getKey())
                    && !cache.containsKey(entry.getKey()) && !displayPreviews.containsKey(entry.getKey());
            boolean needsThumbnail = !thumbnails.containsKey(entry.getKey());
            if ((!needsDisplay && !needsThumbnail) || previewTasks.containsKey(entry.getKey())
                    || previewFailures.contains(entry.getKey())) continue;
            ImageCatalog.ImageRecord record = find(entry.getKey());
            if (record == null) continue;
            PreviewTask task = new PreviewTask(record, entry.getValue(), sequence.getAndIncrement(),
                    source, sourceIdentity, generation);
            previewTasks.put(record.id, task);
            previewWorkers.execute(task);
        }
        trimCache();
    }

    private void cancelDistant(Set<String> wanted) {
        List<LoadTask> obsolete = new ArrayList<>();
        for (Map.Entry<String, LoadTask> entry : tasks.entrySet()) {
            if (!wanted.contains(entry.getKey())) obsolete.add(entry.getValue());
        }
        for (LoadTask task : obsolete) {
            task.cancel(true);
            workers.remove(task);
            tasks.remove(task.record.id);
        }
    }

    private void cancelDistantPreviews(Set<String> wanted) {
        List<PreviewTask> obsolete = new ArrayList<>();
        for (Map.Entry<String, PreviewTask> entry : previewTasks.entrySet()) {
            if (!wanted.contains(entry.getKey())) obsolete.add(entry.getValue());
        }
        for (PreviewTask task : obsolete) {
            task.cancel(true);
            previewWorkers.remove(task);
            previewTasks.remove(task.record.id);
        }
    }

    Loaded get(String id) {
        synchronized (lock) { return cache.get(id); }
    }

    DisplayPreview getDisplayPreview(String id) {
        synchronized (lock) {
            Loaded loaded = cache.get(id);
            if (loaded != null) {
                return new DisplayPreview(loaded.preview, loaded.orientation,
                        loaded.image.getWidth(), loaded.image.getHeight());
            }
            return displayPreviews.get(id);
        }
    }

    BufferedImage getThumbnail(String id) {
        synchronized (lock) { return thumbnails.get(id); }
    }

    boolean loading(String id) {
        synchronized (lock) { return tasks.containsKey(id); }
    }

    private ImageCatalog.ImageRecord find(String id) {
        return imagesById.get(id);
    }

    private void store(String id, Loaded loaded) {
        synchronized (lock) {
            DisplayPreview oldPreview = displayPreviews.remove(id);
            if (oldPreview != null) cachedBytes -= displayBytes(oldPreview.image());
            Loaded previous = cache.put(id, loaded);
            if (previous != null) cachedBytes -= previous.bytes;
            cachedBytes += loaded.bytes;
            trimCache();
        }
    }

    private void storePreviews(String id, ImageCatalog.Previews previews) {
        synchronized (lock) {
            if (wantedThumbnails.contains(id)) {
                BufferedImage previous = thumbnails.put(id, previews.thumbnail());
                if (previous != null) thumbnailBytes -= imageBytes(previous);
                thumbnailBytes += imageBytes(previews.thumbnail());
                trimThumbnails();
            }
            if (wantedDisplayPreviews.contains(id) && !cache.containsKey(id)) {
                DisplayPreview value = new DisplayPreview(previews.display(), previews.orientation(),
                        previews.width(), previews.height());
                DisplayPreview previous = displayPreviews.put(id, value);
                if (previous != null) cachedBytes -= displayBytes(previous.image());
                cachedBytes += displayBytes(value.image());
            }
            trimCache();
        }
    }

    private void storeThumbnail(String id, BufferedImage thumbnail) {
        synchronized (lock) {
            if (!wantedThumbnails.contains(id)) return;
            BufferedImage previous = thumbnails.put(id, thumbnail);
            if (previous != null) thumbnailBytes -= imageBytes(previous);
            thumbnailBytes += imageBytes(thumbnail);
            trimThumbnails();
        }
    }

    private void trimCache() {
        while (cachedBytes > ImageCatalog.MAX_CACHE_BYTES) {
            boolean removed = false;
            var fullIterator = cache.entrySet().iterator();
            while (fullIterator.hasNext()) {
                Map.Entry<String, Loaded> entry = fullIterator.next();
                if (entry.getKey().equals(currentId) || entry.getKey().equals(nextId)) continue;
                Loaded loaded = entry.getValue();
                fullIterator.remove();
                cachedBytes -= loaded.bytes;
                if (wantedDisplayPreviews.contains(entry.getKey())) {
                    DisplayPreview display = new DisplayPreview(loaded.preview, loaded.orientation,
                            loaded.image.getWidth(), loaded.image.getHeight());
                    displayPreviews.put(entry.getKey(), display);
                    cachedBytes += displayBytes(display.image());
                }
                removed = true;
                break;
            }
            if (removed) continue;
            var previewIterator = displayPreviews.entrySet().iterator();
            while (previewIterator.hasNext()) {
                Map.Entry<String, DisplayPreview> entry = previewIterator.next();
                if (entry.getKey().equals(currentId) || entry.getKey().equals(nextId)) continue;
                cachedBytes -= displayBytes(entry.getValue().image());
                previewIterator.remove();
                removed = true;
                break;
            }
            if (!removed) break;
        }
    }

    private void trimThumbnails() {
        var iterator = thumbnails.entrySet().iterator();
        while (thumbnailBytes > MAX_THUMBNAIL_CACHE_BYTES && iterator.hasNext()) {
            Map.Entry<String, BufferedImage> entry = iterator.next();
            thumbnailBytes -= imageBytes(entry.getValue());
            iterator.remove();
        }
    }

    private static long displayBytes(BufferedImage image) { return imageBytes(image); }
    private static long imageBytes(BufferedImage image) {
        return (long) image.getWidth() * image.getHeight() * 4L;
    }

    @Override public void close() {
        synchronized (lock) {
            for (LoadTask task : new ArrayList<>(tasks.values())) task.cancel(true);
            for (PreviewTask task : new ArrayList<>(previewTasks.values())) task.cancel(true);
            tasks.clear();
            previewTasks.clear();
            cache.clear();
            displayPreviews.clear();
            thumbnails.clear();
            cachedBytes = 0;
            thumbnailBytes = 0;
        }
        workers.shutdownNow();
        previewWorkers.shutdownNow();
    }

    private final class LoadTask extends FutureTask<Loaded> implements Comparable<Runnable> {
        private final ImageCatalog.ImageRecord record;
        private final int priority;
        private final long order;
        private final long taskGeneration;

        LoadTask(ImageCatalog.ImageRecord record, int priority, long order, Path taskSource,
                 ImageCatalog.Identity taskSourceIdentity, long taskGeneration) {
            super(() -> {
                ImageCatalog.Decoded decoded = ImageCatalog.decode(taskSource, record, taskSourceIdentity);
                return new Loaded(decoded.image(), decoded.preview(), decoded.sha256(),
                        decoded.decodedBytes(), decoded.orientation());
            });
            this.record = record;
            this.priority = priority;
            this.order = order;
            this.taskGeneration = taskGeneration;
        }

        @Override public int compareTo(Runnable runnable) {
            LoadTask other = (LoadTask) runnable;
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(order, other.order);
        }

        @Override protected void done() {
            synchronized (lock) { tasks.remove(record.id, this); }
            synchronized (lock) { if (taskGeneration != generation) return; }
            if (isCancelled()) return;
            String error = null;
            try {
                Loaded loaded = get();
                record.sha256 = loaded.sha256;
                record.loadError = null;
                store(record.id, loaded);
                storeThumbnail(record.id, ImageCatalog.thumbnailFromPreview(loaded.preview));
            } catch (Exception failure) {
                Throwable cause = failure.getCause();
                error = cause instanceof IOException || cause instanceof RuntimeException
                        ? cause.getMessage() : failure.getMessage();
                if (error == null || error.isBlank()) error = "This image could not be loaded.";
                record.loadError = error;
            }
            String resultError = error;
            javax.swing.SwingUtilities.invokeLater(() -> completion.accept(record.id, resultError));
        }
    }

    private final class PreviewTask extends FutureTask<ImageCatalog.Previews> implements Comparable<Runnable> {
        private final ImageCatalog.ImageRecord record;
        private final int priority;
        private final long order;
        private final long taskGeneration;

        PreviewTask(ImageCatalog.ImageRecord record, int priority, long order, Path taskSource,
                    ImageCatalog.Identity taskSourceIdentity, long taskGeneration) {
            super(() -> ImageCatalog.decodePreviews(taskSource, record, taskSourceIdentity));
            this.record = record;
            this.priority = priority;
            this.order = order;
            this.taskGeneration = taskGeneration;
        }

        @Override public int compareTo(Runnable runnable) {
            PreviewTask other = (PreviewTask) runnable;
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(order, other.order);
        }

        @Override protected void done() {
            ImageCatalog.Previews result = null;
            try { result = get(); }
            catch (Exception ignored) { }
            synchronized (lock) {
                previewTasks.remove(record.id, this);
                if (taskGeneration != generation || isCancelled()) return;
                if (result == null) {
                    if (wantedThumbnails.contains(record.id)) previewFailures.add(record.id);
                    return;
                }
                record.sha256 = result.sha256();
                storePreviews(record.id, result);
            }
            javax.swing.SwingUtilities.invokeLater(() -> completion.accept(record.id, null));
        }
    }
}
