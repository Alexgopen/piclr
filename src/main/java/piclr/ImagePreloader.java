package piclr;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/** Two-worker, prioritized look-ahead decoder with an LRU memory cap. */
final class ImagePreloader implements AutoCloseable {
    record Loaded(BufferedImage image, String sha256, long bytes, int orientation) {}
    private static final int LOOK_AHEAD = 12;
    private static final int KEEP_PREVIOUS = 2;

    private final Object lock = new Object();
    private final AtomicLong sequence = new AtomicLong();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
            new PriorityBlockingQueue<>());
    private final Map<String, LoadTask> tasks = new HashMap<>();
    private final LinkedHashMap<String, Loaded> cache = new LinkedHashMap<>(32, .75f, true);
    private long cachedBytes;
    private Path source;
    private ImageCatalog.Identity sourceIdentity;
    private List<ImageCatalog.ImageRecord> images = List.of();
    private String currentId;
    private long generation;
    private final BiConsumer<String, String> completion;

    ImagePreloader(BiConsumer<String, String> completion) {
        this.completion = completion;
        workers.setThreadFactory(runnable -> {
            Thread thread = new Thread(runnable, "piclr-image-loader");
            thread.setDaemon(true);
            return thread;
        });
    }

    void update(Path newSource, ImageCatalog.Identity identity,
                List<ImageCatalog.ImageRecord> newImages, int index) {
        synchronized (lock) {
            if (!java.util.Objects.equals(source, newSource) || sourceIdentity != identity) {
                generation++;
                for (LoadTask task : tasks.values()) {
                    task.cancel(true);
                    workers.remove(task);
                }
                tasks.clear();
                cache.clear();
                cachedBytes = 0;
                source = newSource;
                sourceIdentity = identity;
            }
            images = newImages;
            if (index < 0 || index >= images.size()) {
                currentId = null;
                cancelDistant(java.util.Set.of());
                return;
            }

            currentId = images.get(index).id;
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

    private void cancelDistant(java.util.Set<String> wanted) {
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

    Loaded get(String id) {
        synchronized (lock) { return cache.get(id); }
    }

    boolean loading(String id) {
        synchronized (lock) { return tasks.containsKey(id); }
    }

    private ImageCatalog.ImageRecord find(String id) {
        for (ImageCatalog.ImageRecord image : images) if (image.id.equals(id)) return image;
        return null;
    }

    private void store(String id, Loaded loaded) {
        synchronized (lock) {
            Loaded previous = cache.put(id, loaded);
            if (previous != null) cachedBytes -= previous.bytes;
            cachedBytes += loaded.bytes;
            trimCache();
        }
    }

    private void trimCache() {
        var iterator = cache.entrySet().iterator();
        while (cachedBytes > ImageCatalog.MAX_CACHE_BYTES && iterator.hasNext()) {
            Map.Entry<String, Loaded> entry = iterator.next();
            if (entry.getKey().equals(currentId)) continue;
            cachedBytes -= entry.getValue().bytes;
            iterator.remove();
        }
    }

    @Override public void close() {
        synchronized (lock) {
            for (LoadTask task : tasks.values()) task.cancel(true);
            tasks.clear();
            cache.clear();
            cachedBytes = 0;
        }
        workers.shutdownNow();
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
                return new Loaded(decoded.image(), decoded.sha256(), decoded.decodedBytes(), decoded.orientation());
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

}
