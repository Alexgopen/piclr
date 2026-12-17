package piclr;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;

@SuppressWarnings("serial")
final class PiclrWindow extends JFrame {
    private static final Color INK = new Color(0x24232a);
    private static final Color MUTED = new Color(0x85818a);
    private static final Color LINE = new Color(0xe8e4e1);
    private static final Color SURFACE = new Color(0xfffdfc);
    private static final Color CORAL = new Color(0xf06468);
    private static final Color VIOLET = new Color(0x7778e8);
    private static final Color GREEN = new Color(0x56b89c);
    private static final Color CARD = new Color(0x202129);
    private static final int BASE_WIDTH = 1200;
    private static final int BASE_HEIGHT = 820;

    private final Image appIcon;
    private final Canvas canvas = new Canvas();
    private final ImagePreloader preloader = new ImagePreloader((id, error) -> {
        if (current() != null && current().id.equals(id) && error != null) status = error;
        canvas.repaint();
    });
    private final Path journalDirectory = SafeApply.journalDirectory();
    private final Deque<Change> undo = new ArrayDeque<>();
    private final Deque<Change> redo = new ArrayDeque<>();
    private final Set<String> inFlight = new HashSet<>();
    private List<ImageCatalog.ImageRecord> images = new ArrayList<>();
    private Path source;
    private ImageCatalog.Identity sourceIdentity;
    private Path target;
    private SafeApply.DestinationLease destinationLease;
    private int cursor;
    private int appliedLeft;
    private int appliedRight;
    private String status = "Choose a Source folder above. Your photos stay untouched until you Save.";
    private String applyError;
    private String recoveryId;
    private boolean scanning;
    private boolean applyPreparing;
    private boolean applying;
    private boolean swipeBusy;
    private final List<SwipeAnimation> swipeAnimations = new ArrayList<>();
    private boolean pointerDown;
    private double pointerStartX;
    private double pointerStartY;
    private Timer swipeTimer;
    private Timer loadingTimer;
    private int lastCursorForPreload = -1;
    private Path lastSourceForPreload;

    PiclrWindow(Image icon) {
        super("PICLR");
        appIcon = icon;
        if (icon != null) setIconImages(List.of(icon));
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setMinimumSize(new Dimension(800, 600));
        setSize(BASE_WIDTH, BASE_HEIGHT);
        setLocationRelativeTo(null);
        setContentPane(canvas);
        installKeys();
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent event) {
                preloader.close();
                if (loadingTimer != null) loadingTimer.stop();
                if (swipeTimer != null) swipeTimer.stop();
            }
        });
        loadingTimer = new Timer(90, event -> canvas.repaint());
        loadingTimer.start();
        javax.swing.SwingUtilities.invokeLater(this::offerRecovery);
    }

    private ImageCatalog.ImageRecord current() {
        if (cursor < 0 || cursor >= images.size()) return null;
        ImageCatalog.ImageRecord item = images.get(cursor);
        return inFlight.contains(item.id) ? null : item;
    }

    private int nextReviewable(int start) {
        for (int i = Math.max(0, start); i < images.size(); i++) if (!inFlight.contains(images.get(i).id)) return i;
        return -1;
    }

    private int previousReviewable(int start) {
        for (int i = Math.min(start, images.size()) - 1; i >= 0; i--) if (!inFlight.contains(images.get(i).id)) return i;
        return -1;
    }

    private void refreshPreloader() {
        if (source == null) {
            preloader.update(null, null, List.of(), -1);
            lastCursorForPreload = -1;
            lastSourceForPreload = null;
            return;
        }
        if (cursor != lastCursorForPreload || !source.equals(lastSourceForPreload)) {
            preloader.update(source, sourceIdentity, List.copyOf(images), cursor);
            lastCursorForPreload = cursor;
            lastSourceForPreload = source;
        }
    }

    private void installKeys() {
        var input = canvas.getInputMap(JPanel.WHEN_IN_FOCUSED_WINDOW);
        var actions = canvas.getActionMap();
        bind(input, actions, "LEFT", "sort-left", () -> classify(ImageCatalog.Side.LEFT));
        bind(input, actions, "RIGHT", "sort-right", () -> classify(ImageCatalog.Side.RIGHT));
        bind(input, actions, "UP", "previous", () -> navigate(-1));
        bind(input, actions, "DOWN", "next", () -> navigate(1));
        bind(input, actions, "ctrl Z", "undo", this::undo);
        bind(input, actions, "ctrl shift Z", "redo", this::redo);
    }

    private static void bind(javax.swing.InputMap input, javax.swing.ActionMap actions,
                             String stroke, String name, Runnable runnable) {
        input.put(KeyStroke.getKeyStroke(stroke), name);
        actions.put(name, new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent event) { runnable.run(); }
        });
    }

    private void chooseSource() {
        if (scanning || applying || applyPreparing || swipeBusy) return;
        if (destinationLease != null) {
            showStatus("Finish this Target before choosing a different Source.");
            return;
        }
        Path selected = FolderPickerDialog.chooseSource(this, source);
        if (selected == null) return;
        boolean staged = images.stream().anyMatch(image -> image.decision != null);
        if (staged && javax.swing.JOptionPane.showConfirmDialog(this,
                "Start with a different folder? Unsaved choices will be cleared. Your photos will stay where they are.",
                "Choose another Source", javax.swing.JOptionPane.OK_CANCEL_OPTION,
                javax.swing.JOptionPane.QUESTION_MESSAGE) != javax.swing.JOptionPane.OK_OPTION) return;
        scanSource(selected);
    }

    private void scanSource(Path selected) {
        scanning = true;
        status = "Looking for photos…";
        canvas.repaint();
        new SwingWorker<ImageCatalog.ScanResult, Void>() {
            @Override protected ImageCatalog.ScanResult doInBackground() throws Exception {
                return ImageCatalog.scan(selected, destinationLease == null ? null : destinationLease.target());
            }
            @Override protected void done() {
                scanning = false;
                try {
                    ImageCatalog.ScanResult result = get();
                    source = result.root();
                    sourceIdentity = result.identity();
                    images = new ArrayList<>(result.images());
                    cursor = images.isEmpty() ? 0 : 0;
                    target = null;
                    destinationLease = null;
                    appliedLeft = 0;
                    appliedRight = 0;
                    undo.clear();
                    redo.clear();
                    inFlight.clear();
                    applyError = null;
                    recoveryId = null;
                    lastCursorForPreload = -1;
                    refreshPreloader();
                    status = images.isEmpty() ? "No supported photos found in this folder."
                            : "Found " + images.size() + " photos. Your files are unchanged.";
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    status = "Folder scan was interrupted.";
                } catch (ExecutionException error) {
                    status = message(error.getCause());
                }
                canvas.repaint();
            }
        }.execute();
    }

    private void chooseTarget() {
        if (scanning || applying || applyPreparing || swipeBusy) return;
        if (destinationLease != null) {
            showStatus("This Target was created for the current sorting session and is locked.");
            return;
        }
        String defaultName = target == null || target.getFileName() == null ? "Sorted" : target.getFileName().toString();
        Path start = target == null ? source : target.getParent();
        FolderPickerDialog.TargetChoice choice = FolderPickerDialog.chooseTarget(this, start, defaultName);
        if (choice == null) return;
        target = choice.parent().resolve(choice.folderName()).toAbsolutePath().normalize();
        applyError = null;
        showStatus("Target set. PICLR will create it only when you press Save.");
    }

    private void reviewSave() {
        if (applying || applyPreparing || swipeBusy) return;
        if (source == null) { showStatus("Choose a Source folder first."); return; }
        if (target == null) { showStatus("Choose a Target location and new folder name."); return; }
        List<ImageCatalog.ImageRecord> staged = images.stream()
                .filter(image -> image.decision != null && !inFlight.contains(image.id)).toList();
        if (staged.isEmpty()) { showStatus("Swipe at least one photo left or right before saving."); return; }
        applyPreparing = true;
        status = "Checking your selected photos and Target…";
        canvas.repaint();
        int unclassified = (int) images.stream().filter(image -> image.decision == null && !inFlight.contains(image.id)).count();
        Path selectedTarget = target;
        SafeApply.DestinationLease lease = destinationLease;
        new SwingWorker<SafeApply.Plan, Void>() {
            String error;
            @Override protected SafeApply.Plan doInBackground() {
                try { return SafeApply.prepare(source, sourceIdentity, selectedTarget, lease, staged, unclassified); }
                catch (Exception failure) { error = message(failure); return null; }
            }
            @Override protected void done() {
                applyPreparing = false;
                SafeApply.Plan plan = null;
                try { plan = get(); }
                catch (Exception failure) { error = message(failure); }
                if (plan != null) showSaveDialog(plan);
                else showSaveDialog(null, error == null ? "Preflight validation failed." : error, staged, unclassified);
                canvas.repaint();
            }
        }.execute();
    }

    private void showSaveDialog(SafeApply.Plan plan) {
        showSaveDialog(plan, null, images.stream().filter(image -> image.decision != null && !inFlight.contains(image.id)).toList(),
                (int) images.stream().filter(image -> image.decision == null && !inFlight.contains(image.id)).count());
    }

    private void showSaveDialog(SafeApply.Plan plan, String error,
                                List<ImageCatalog.ImageRecord> staged, int unclassified) {
        JDialog dialog = new JDialog(this, "Save photos", true);
        JPanel content = dialogSurface();
        JLabel title = dialogLabel("Save these photos?", 22, INK, Font.BOLD);
        content.add(title);
        content.add(gap(8));
        String sourceName = source == null ? "Not selected" : source.toString();
        String targetName = target == null ? "Not selected" : target.toString();
        int left = (int) staged.stream().filter(image -> image.decision == ImageCatalog.Side.LEFT).count();
        int right = staged.size() - left;
        long bytes = staged.stream().mapToLong(image -> image.size).sum();
        JLabel summary = dialogLabel("Source  " + sourceName + "\nTarget  " + targetName
                + "\n\nLeft  " + left + "     Right  " + right + "     Unclassified  " + unclassified
                + "\nLiked  " + (int) staged.stream().filter(image -> image.liked).count()
                + "     Total size  " + formatBytes(bytes), 13, MUTED, Font.PLAIN);
        summary.setVerticalAlignment(JLabel.TOP);
        content.add(summary);
        content.add(gap(15));
        JLabel review = dialogLabel("Review selected photos", 13, INK, Font.BOLD);
        content.add(review);
        String[] choices = staged.stream().map(image -> (image.decision == ImageCatalog.Side.LEFT ? "LEFT" : "RIGHT")
                + (image.liked ? "  ♥" : "") + "   " + image.relativePath).toArray(String[]::new);
        JList<String> list = new JList<>(choices);
        list.setFont(new Font("Dialog", Font.PLAIN, 13));
        list.setForeground(INK);
        list.setBackground(new Color(0xf9f7f6));
        JScrollPane scroll = new JScrollPane(list);
        scroll.setBorder(BorderFactory.createLineBorder(LINE));
        scroll.setPreferredSize(new Dimension(540, Math.min(210, Math.max(90, choices.length * 24))));
        content.add(scroll);
        if (error != null) {
            content.add(gap(12));
            JLabel errors = dialogLabel("Can't save yet: " + error, 13, new Color(0xb33d4d), Font.BOLD);
            errors.setVerticalAlignment(JLabel.TOP);
            content.add(errors);
        }
        content.add(gap(18));
        JPanel buttons = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 10, 0));
        buttons.setOpaque(false);
        ActionButton back = new ActionButton("Go back", false);
        ActionButton save = new ActionButton("Save photos", true);
        save.setEnabled(plan != null);
        back.addActionListener(event -> dialog.dispose());
        save.addActionListener(event -> { dialog.dispose(); if (plan != null) startApply(plan); });
        buttons.add(back);
        buttons.add(save);
        content.add(buttons);
        dialog.setContentPane(content);
        dialog.pack();
        dialog.setMinimumSize(new Dimension(620, 420));
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    private JPanel dialogSurface() {
        JPanel panel = new JPanel();
        panel.setLayout(new javax.swing.BoxLayout(panel, javax.swing.BoxLayout.Y_AXIS));
        panel.setBackground(SURFACE);
        panel.setBorder(new EmptyBorder(24, 26, 22, 26));
        return panel;
    }

    private static JLabel dialogLabel(String text, int size, Color color, int weight) {
        JLabel label = new JLabel("<html>" + text.replace("&", "&amp;").replace("<", "&lt;")
                .replace("\n", "<br>") + "</html>");
        label.setFont(new Font("Dialog", weight, size));
        label.setForeground(color);
        label.setAlignmentX(0f);
        return label;
    }

    private static JPanel gap(int height) {
        JPanel panel = new JPanel();
        panel.setOpaque(false);
        panel.setPreferredSize(new Dimension(1, height));
        panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, height));
        return panel;
    }

    private void startApply(SafeApply.Plan plan) {
        applyPreparing = false;
        applying = true;
        applyError = null;
        recoveryId = null;
        for (SafeApply.Move move : plan.moves) inFlight.add(move.id());
        normalizeCursor();
        lastCursorForPreload = -1;
        refreshPreloader();
        status = "Saving in the background…";
        canvas.repaint();
        new SwingWorker<SafeApply.Result, SafeApply.Progress>() {
            @Override protected SafeApply.Result doInBackground() {
                return SafeApply.apply(plan, journalDirectory, this::publish);
            }
            @Override protected void process(List<SafeApply.Progress> progress) {
                if (!progress.isEmpty()) {
                    SafeApply.Progress latest = progress.get(progress.size() - 1);
                    status = "Saving " + latest.completed() + " of " + latest.total() + " photos…";
                    canvas.repaint();
                }
            }
            @Override protected void done() {
                applying = false;
                try {
                    SafeApply.Result result = get();
                    destinationLease = result.lease() == null ? destinationLease : result.lease();
                    if (destinationLease != null) target = destinationLease.target();
                    Set<String> moved = new HashSet<>(result.movedIds());
                    for (ImageCatalog.ImageRecord image : images) {
                        if (moved.contains(image.id)) {
                            if (image.decision == ImageCatalog.Side.LEFT) appliedLeft++;
                            else if (image.decision == ImageCatalog.Side.RIGHT) appliedRight++;
                        }
                        inFlight.remove(image.id);
                    }
                    images.removeIf(image -> moved.contains(image.id));
                    undo.removeIf(change -> moved.contains(change.id));
                    redo.removeIf(change -> moved.contains(change.id));
                    recoveryId = result.success() ? null : result.journalId();
                    applyError = result.error();
                    status = result.success()
                            ? "Saved " + result.moved() + " photos. Unclassified photos stayed in Source."
                            : "Saved " + result.moved() + " of " + result.total() + ". Remaining photos stayed in Source.";
                    normalizeCursor();
                    lastCursorForPreload = -1;
                    refreshPreloader();
                } catch (Exception error) {
                    for (SafeApply.Move move : plan.moves) inFlight.remove(move.id());
                    status = "Save stopped. Your remaining photos are still in Source.";
                    applyError = message(error);
                }
                canvas.repaint();
                if (applyError != null) javax.swing.JOptionPane.showMessageDialog(PiclrWindow.this,
                        applyError + (recoveryId == null ? "" : "\n\nYou can retry verified pending moves using Save."),
                        "Save stopped", javax.swing.JOptionPane.ERROR_MESSAGE);
            }
        }.execute();
    }

    private void offerRecovery() {
        List<SafeApply.Recovery> recoveries = SafeApply.recoveries(journalDirectory);
        if (recoveries.isEmpty()) return;
        SafeApply.Recovery recovery = recoveries.get(0);
        int answer = javax.swing.JOptionPane.showConfirmDialog(this,
                "A previous save stopped after " + recovery.moved() + " of " + recovery.total()
                        + " photos. Resume the verified remaining moves to:\n" + recovery.target() + "?",
                "Resume previous save", javax.swing.JOptionPane.YES_NO_OPTION,
                javax.swing.JOptionPane.QUESTION_MESSAGE);
        if (answer == javax.swing.JOptionPane.YES_OPTION) resumeRecovery(recovery.id());
    }

    private void resumeRecovery(String id) {
        applying = true;
        status = "Checking the previous save…";
        canvas.repaint();
        new SwingWorker<SafeApply.Result, SafeApply.Progress>() {
            @Override protected SafeApply.Result doInBackground() {
                return SafeApply.resume(journalDirectory, id, this::publish);
            }
            @Override protected void process(List<SafeApply.Progress> progress) {
                if (!progress.isEmpty()) {
                    SafeApply.Progress latest = progress.get(progress.size() - 1);
                    status = "Resuming " + latest.completed() + " of " + latest.total() + "…";
                    canvas.repaint();
                }
            }
            @Override protected void done() {
                applying = false;
                try {
                    SafeApply.Result result = get();
                    status = result.success() ? "Previous save recovered. " + result.moved() + " photos are in Target."
                            : "Recovery stopped safely: " + result.error();
                    if (!result.success()) applyError = result.error();
                } catch (Exception error) { status = "Recovery stopped safely: " + message(error); }
                canvas.repaint();
            }
        }.execute();
    }

    private void classify(ImageCatalog.Side side) {
        ImageCatalog.ImageRecord image = current();
        if (image == null || scanning || applyPreparing || preloader.get(image.id) == null) {
            if (image != null && preloader.get(image.id) == null) showStatus("Wait for this photo to finish loading.");
            return;
        }
        ImagePreloader.Loaded loaded = preloader.get(image.id);
        stage(image, side, image.liked);
        swipeAnimations.add(new SwipeAnimation(canvas.snapshotCard(image, loaded), side, System.nanoTime()));
        while (swipeAnimations.size() > 10) swipeAnimations.remove(0);
        swipeBusy = true;
        if (swipeTimer == null) {
            swipeTimer = new Timer(16, event -> advanceSwipeAnimations());
            swipeTimer.setCoalesce(true);
        }
        if (!swipeTimer.isRunning()) swipeTimer.start();
        canvas.repaint();
    }

    private void advanceSwipeAnimations() {
        long now = System.nanoTime();
        var iterator = swipeAnimations.iterator();
        while (iterator.hasNext()) {
            SwipeAnimation animation = iterator.next();
            double t = Math.min(1.0, (now - animation.started) / 300_000_000.0);
            animation.progress = t * t * (3 - 2 * t);
            if (animation.isFullyOutside(animation.progress)) {
                if (animation.offscreenSince == 0) animation.offscreenSince = now;
                if (t >= 1 && now - animation.offscreenSince >= 32_000_000) iterator.remove();
            } else {
                animation.offscreenSince = 0;
            }
        }
        swipeBusy = !swipeAnimations.isEmpty();
        if (!swipeBusy) swipeTimer.stop();
        canvas.repaint();
    }

    private void stage(ImageCatalog.ImageRecord image, ImageCatalog.Side side, boolean liked) {
        int index = images.indexOf(image);
        if (index < 0 || inFlight.contains(image.id)) return;
        Change change = new Change(image.id, image.decision, image.liked, side, liked,
                index, nextReviewable(index + 1));
        image.decision = side;
        image.liked = liked;
        if (change.previousSide != change.nextSide || change.previousLiked != change.nextLiked) {
            undo.push(change);
            redo.clear();
        }
        int next = nextReviewable(index + 1);
        cursor = next >= 0 ? next : images.size();
        showStatus(side == ImageCatalog.Side.LEFT ? "Staged for Left." : "Staged for Right.");
        refreshPreloader();
    }

    private void toggleLike() {
        ImageCatalog.ImageRecord image = current();
        if (image == null || swipeBusy || applyPreparing || preloader.get(image.id) == null) return;
        boolean before = image.liked;
        image.liked = !before;
        undo.push(new Change(image.id, image.decision, before, image.decision, image.liked, cursor, -1));
        redo.clear();
        canvas.repaint();
    }

    private void navigate(int direction) {
        if (swipeBusy || scanning || applyPreparing) return;
        int next = direction < 0 ? previousReviewable(cursor) : nextReviewable(cursor + 1);
        if (next < 0) return;
        cursor = next;
        refreshPreloader();
        canvas.repaint();
    }

    private void undo() {
        if (applying || applyPreparing || swipeBusy) return;
        Change change = popAvailable(undo);
        if (change == null) return;
        applyChange(change, false);
        redo.push(change);
        canvas.repaint();
    }

    private void redo() {
        if (applying || applyPreparing || swipeBusy) return;
        Change change = popAvailable(redo);
        if (change == null) return;
        applyChange(change, true);
        undo.push(change);
        canvas.repaint();
    }

    private Change popAvailable(Deque<Change> stack) {
        while (!stack.isEmpty()) {
            Change change = stack.pop();
            if (!inFlight.contains(change.id)) return change;
        }
        return null;
    }

    private void applyChange(Change change, boolean forward) {
        int index = findIndex(change.id);
        if (index < 0) return;
        ImageCatalog.ImageRecord image = images.get(index);
        image.decision = forward ? change.nextSide : change.previousSide;
        image.liked = forward ? change.nextLiked : change.previousLiked;
        cursor = forward && change.cursorAfter >= 0 ? nextReviewable(change.cursorAfter) : index;
        if (cursor < 0) cursor = index;
        refreshPreloader();
    }

    private int findIndex(String id) {
        for (int i = 0; i < images.size(); i++) if (images.get(i).id.equals(id)) return i;
        return -1;
    }

    private void normalizeCursor() {
        if (images.isEmpty()) { cursor = 0; return; }
        if (cursor >= 0 && cursor < images.size() && !inFlight.contains(images.get(cursor).id)) return;
        int next = nextReviewable(Math.min(cursor, images.size()-1));
        if (next < 0) next = previousReviewable(images.size());
        cursor = Math.max(0, next);
    }

    private void showStatus(String message) {
        status = message;
        canvas.repaint();
    }

    private static String message(Throwable throwable) {
        if (throwable == null) return "Something went wrong.";
        String text = throwable.getMessage();
        if (text == null || text.isBlank()) text = throwable.toString();
        return text;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
        return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
    }

    private static String shortText(String value, int max) {
        if (value.length() <= max) return value;
        return "…" + value.substring(value.length() - max + 1);
    }

    private static String leafName(Path path) {
        return path.getFileName() == null ? path.toString() : path.getFileName().toString();
    }

    private record Change(String id, ImageCatalog.Side previousSide, boolean previousLiked,
                          ImageCatalog.Side nextSide, boolean nextLiked,
                          int previousIndex, int cursorAfter) {}

    private static final class SwipeAnimation {
        final BufferedImage card;
        final ImageCatalog.Side side;
        final long started;
        double progress;
        long offscreenSince;

        SwipeAnimation(BufferedImage card, ImageCatalog.Side side, long started) {
            this.card = card;
            this.side = side;
            this.started = started;
        }

        double travelDistance() {
            double angle = Math.toRadians(12);
            double rotatedHalfWidth = (Math.cos(angle) * card.getWidth()
                    + Math.sin(angle) * card.getHeight()) / 2;
            return BASE_WIDTH / 2.0 + rotatedHalfWidth + 36;
        }

        boolean isFullyOutside(double progress) {
            double angle = Math.toRadians(12) * progress;
            double rotatedHalfWidth = (Math.abs(Math.cos(angle)) * card.getWidth()
                    + Math.abs(Math.sin(angle)) * card.getHeight()) / 2;
            double centerX = BASE_WIDTH / 2.0
                    + (side == ImageCatalog.Side.LEFT ? -1 : 1) * travelDistance() * progress;
            return side == ImageCatalog.Side.LEFT
                    ? centerX + rotatedHalfWidth <= 0
                    : centerX - rotatedHalfWidth >= BASE_WIDTH;
        }
    }

    @SuppressWarnings("serial")
    private final class Canvas extends JPanel {
        private double scale = 1;
        private double offsetX;
        private double offsetY;
        private Rectangle card;
        private Rectangle sourceButton;
        private Rectangle targetButton;
        private Rectangle saveButton;
        private Rectangle heartButton;

        Canvas() {
            setPreferredSize(new Dimension(BASE_WIDTH, BASE_HEIGHT));
            setFocusable(true);
            setBackground(new Color(0xf5f3f1));
            setCursor(Cursor.getDefaultCursor());
            MouseAdapter mouse = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent event) {
                    requestFocusInWindow();
                    PointLogical point = logical(event.getX(), event.getY());
                    if (event.getClickCount() == 2 && card != null && card.contains(point.x, point.y)) {
                        inspectCurrent();
                        return;
                    }
                    if (card != null && card.contains(point.x, point.y) && current() != null) {
                        pointerDown = true;
                        pointerStartX = point.x;
                        pointerStartY = point.y;
                    }
                }
                @Override public void mouseReleased(MouseEvent event) {
                    PointLogical point = logical(event.getX(), event.getY());
                    if (pointerDown) {
                        double dx = point.x - pointerStartX;
                        double dy = point.y - pointerStartY;
                        pointerDown = false;
                        if (Math.abs(dx) > 70 && Math.abs(dx) > Math.abs(dy) * 1.25) {
                            classify(dx < 0 ? ImageCatalog.Side.LEFT : ImageCatalog.Side.RIGHT);
                            return;
                        }
                    }
                    if (sourceButton != null && sourceButton.contains(point.x, point.y)) chooseSource();
                    else if (targetButton != null && targetButton.contains(point.x, point.y)) chooseTarget();
                    else if (saveButton != null && saveButton.contains(point.x, point.y)) reviewSave();
                    else if (heartButton != null && heartButton.contains(point.x, point.y)) toggleLike();
                }
                @Override public void mouseMoved(MouseEvent event) {
                    PointLogical point = logical(event.getX(), event.getY());
                    boolean hand = (sourceButton != null && sourceButton.contains(point.x, point.y))
                            || (targetButton != null && targetButton.contains(point.x, point.y))
                            || (saveButton != null && saveButton.contains(point.x, point.y))
                            || (heartButton != null && heartButton.contains(point.x, point.y));
                    setCursor(Cursor.getPredefinedCursor(hand ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
        }

        private PointLogical logical(int x, int y) {
            return new PointLogical((x - offsetX) / scale, (y - offsetY) / scale);
        }

        @Override protected void paintComponent(Graphics raw) {
            super.paintComponent(raw);
            Graphics2D g = (Graphics2D) raw.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            scale = Math.min(getWidth() / (double) BASE_WIDTH, getHeight() / (double) BASE_HEIGHT);
            offsetX = (getWidth() - BASE_WIDTH * scale) / 2;
            offsetY = (getHeight() - BASE_HEIGHT * scale) / 2;
            g.translate(offsetX, offsetY);
            g.scale(scale, scale);
            paintBackground(g);
            paintHeader(g);
            paintProgress(g);
            paintCard(g);
            paintFooter(g);
            paintInfoCard(g);
            g.dispose();
        }

        private void paintBackground(Graphics2D g) {
            g.setPaint(new GradientPaint(0, 0, new Color(0xfffaf7), 0, BASE_HEIGHT, new Color(0xf1eeeb)));
            g.fillRect(0, 0, BASE_WIDTH, BASE_HEIGHT);
        }

        private void paintHeader(Graphics2D g) {
            paintBrandMark(g, 33, 31, 27);
            g.setFont(new Font("Dialog", Font.BOLD, 25));
            g.setColor(new Color(0x29262d));
            g.drawString("piclr", 72, 54);

            sourceButton = new Rectangle(550, 18, 242, 58);
            targetButton = new Rectangle(804, 18, 242, 58);
            saveButton = new Rectangle(1056, 21, 112, 52);
            folderControl(g, sourceButton, "Source", source == null ? "Choose image folder" : shortText(leafName(source), 23), false);
            folderControl(g, targetButton, "Target", target == null ? "Choose save location" : shortText(leafName(target), 22), true);
            rounded(g, saveButton.x, saveButton.y + 3, saveButton.width, saveButton.height, 16, CORAL);
            g.setFont(new Font("Dialog", Font.BOLD, 14));
            g.setColor(Color.WHITE);
            drawCentered(g, scanning ? "Loading…" : applying ? "Saving…" : "Save", saveButton.x, saveButton.y + 3, saveButton.width, saveButton.height);
            if (applyPreparing || applying || scanning) {
                g.setColor(new Color(0x99ffffff, true));
                g.fill(new RoundRectangle2D.Double(saveButton.x, saveButton.y + 3, saveButton.width, saveButton.height, 16, 16));
            }
        }

        private void folderControl(Graphics2D g, Rectangle rect, String heading, String value, boolean targetControl) {
            rounded(g, rect.x, rect.y + 2, rect.width, rect.height, 16, new Color(0x16322823, true));
            rounded(g, rect.x, rect.y, rect.width, rect.height, 16, SURFACE);
            g.setColor(LINE);
            g.setStroke(new BasicStroke(1));
            g.draw(new RoundRectangle2D.Double(rect.x + .5, rect.y + .5, rect.width - 1, rect.height - 1, 16, 16));
            rounded(g, rect.x + 12, rect.y + 9, 38, 38, 12, targetControl ? new Color(0xf0f0ff) : new Color(0xfff0ee));
            drawTransferIcon(g, rect.x + 12, rect.y + 9, targetControl, targetControl ? VIOLET : CORAL);
            g.setColor(MUTED);
            g.setFont(new Font("Dialog", Font.BOLD, 10));
            g.drawString(heading.toUpperCase(Locale.ROOT), rect.x + 61, rect.y + 22);
            g.setColor(INK);
            g.setFont(new Font("Dialog", Font.BOLD, 13));
            g.drawString(value, rect.x + 61, rect.y + 40);
            g.setColor(new Color(0x9a969e));
            g.setFont(new Font("Dialog", Font.PLAIN, 17));
            g.drawString("⌄", rect.x + rect.width - 24, rect.y + 37);
        }

        private void paintProgress(Graphics2D g) {
            if (source == null || images.isEmpty()) return;
            g.setFont(new Font("Dialog", Font.BOLD, 13));
            g.setColor(new Color(0x69636d));
            ImageCatalog.ImageRecord image = current();
            String progress = image == null
                    ? (source == null ? "Choose Source to start" : images.isEmpty() ? "No photos to review" : "All photos staged")
                    : (cursor + 1) + " of " + images.size();
            g.drawString(progress, 165, 125);
            g.setFont(new Font("Dialog", Font.BOLD, 11));
            g.setColor(new Color(0x7778e8));
            g.fillOval(867, 117, 7, 7);
            g.setColor(new Color(0x77727b));
            g.drawString("Swipe left", 880, 124);
            g.setColor(new Color(0xc7c2c5));
            g.drawString("·", 940, 124);
            g.setColor(new Color(0x77727b));
            g.drawString("Swipe right", 954, 124);
            g.setColor(GREEN);
            g.fillOval(1028, 117, 7, 7);
        }

        private void paintCard(Graphics2D g) {
            double cardWidth = Math.min(620, BASE_WIDTH - 90);
            double cardHeight = Math.min(565, BASE_HEIGHT - 255);
            double cardX = (BASE_WIDTH - cardWidth) / 2;
            double cardY = 165;
            card = new Rectangle((int) cardX, (int) cardY, (int) cardWidth, (int) cardHeight);
            ImageCatalog.ImageRecord image = current();
            ImagePreloader.Loaded loaded = image == null ? null : preloader.get(image.id);
            if (swipeAnimations.isEmpty()) {
                paintCardLayer(g, cardX, cardY, cardWidth, cardHeight, image, loaded, true,
                        cursor >= images.size() && !images.isEmpty());
                return;
            }

            heartButton = null;
            double centerX = cardX + cardWidth / 2;
            double centerY = cardY + cardHeight / 2;
            double newestProgress = swipeAnimations.get(swipeAnimations.size() - 1).progress;
            double backScale = .96 + .04 * newestProgress;
            Graphics2D behind = (Graphics2D) g.create();
            behind.translate(centerX, centerY);
            behind.scale(backScale, backScale);
            behind.translate(-centerX, -centerY);
            paintCardLayer(behind, cardX, cardY, cardWidth, cardHeight, image, loaded, false,
                    cursor >= images.size() && !images.isEmpty());
            behind.dispose();

            for (SwipeAnimation animation : swipeAnimations) {
                double direction = animation.side == ImageCatalog.Side.LEFT ? -1 : 1;
                double progress = animation.progress;
                Graphics2D moving = (Graphics2D) g.create();
                moving.translate(centerX + direction * animation.travelDistance() * progress, centerY - 15 * progress);
                moving.rotate(direction * Math.toRadians(12) * progress);
                moving.translate(-centerX, -centerY);
                moving.drawImage(animation.card, (int) cardX, (int) cardY, null);
                moving.dispose();
            }
        }

        private BufferedImage snapshotCard(ImageCatalog.ImageRecord image, ImagePreloader.Loaded loaded) {
            int width = Math.min(620, BASE_WIDTH - 90);
            int height = Math.min(565, BASE_HEIGHT - 255);
            BufferedImage snapshot = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = snapshot.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            paintCardLayer(g, 0, 0, width, height, image, loaded, false, false);
            g.dispose();
            return snapshot;
        }

        private void paintCardLayer(Graphics2D g, double x, double y, double width, double height,
                                    ImageCatalog.ImageRecord image, ImagePreloader.Loaded loaded,
                                    boolean interactive, boolean allCaughtUp) {
            g.setColor(new Color(0x1b171b18, true));
            g.fill(new RoundRectangle2D.Double(x, y + 12, width, height, 30, 30));
            rounded(g, x, y, width, height, 28, CARD);
            if (loaded != null && image != null) {
                BufferedImage picture = loaded.image();
                int displayWidth = ImageCatalog.displayWidth(picture, loaded.orientation());
                int displayHeight = ImageCatalog.displayHeight(picture, loaded.orientation());
                double inset = 22;
                double availableW = width - inset * 2;
                double availableH = height - inset * 2;
                double fit = Math.min(availableW / displayWidth, availableH / displayHeight);
                int drawW = (int) Math.round(displayWidth * fit);
                int drawH = (int) Math.round(displayHeight * fit);
                int drawX = (int) (x + (width - drawW) / 2);
                int drawY = (int) (y + (height - drawH) / 2);
                ImageCatalog.drawOriented(g, picture, loaded.orientation(), drawX, drawY, drawW, drawH);
                paintMetadata(g, image, picture, loaded.orientation(), x, y, width, height);
                paintHeart(g, x + width - 68, y + height - 68, 50, image.liked);
                if (interactive) heartButton = new Rectangle((int) (x + width - 78), (int) (y + height - 78), 70, 70);
                if (image.decision != null) paintDecisionStamp(g, x, y, width, image.decision);
            } else if (image != null && image.loadError != null) {
                paintEmpty(g, x, y, width, height, "This photo couldn't be shown.", shortText(image.loadError, 55), true);
                if (interactive) heartButton = null;
            } else if (allCaughtUp) {
                paintEmpty(g, x, y, width, height, "All caught up", "Undo to revisit a photo, or choose another Source.", false);
                if (interactive) heartButton = null;
            } else if (source == null || images.isEmpty()) {
                paintEmpty(g, x, y, width, height,
                        source == null ? "Ready when you are" : "No supported photos found.",
                        source == null ? "Your next photo will appear here." : "Choose a folder with JPEG, PNG, GIF, or BMP photos.", false);
                if (interactive) heartButton = null;
            } else {
                paintLoading(g, x, y, width, height);
                if (interactive) heartButton = null;
            }
        }

        private void paintEmpty(Graphics2D g, double x, double y, double width, double height,
                                String title, String detail, boolean error) {
            g.setColor(error ? CORAL : new Color(0xff797d));
            g.setFont(new Font("Dialog", Font.PLAIN, 35));
            drawCentered(g, error ? "!" : "✳", x, y + height * .38, width, 30);
            g.setColor(Color.WHITE);
            g.setFont(new Font("Dialog", Font.BOLD, 21));
            drawCentered(g, title, x + 28, y + height * .44, width - 56, 36);
            g.setColor(new Color(0xbcbac4));
            g.setFont(new Font("Dialog", Font.PLAIN, 13));
            drawWrappedCentered(g, detail, (int) x + 105, (int) (y + height * .51), (int) width - 210, 19);
        }

        private void paintLoading(Graphics2D g, double x, double y, double width, double height) {
            g.setColor(new Color(0x9b98a5));
            g.setFont(new Font("Dialog", Font.PLAIN, 14));
            drawCentered(g, "Getting your photo ready…", x, y + height / 2 - 10, width, 24);
            g.setColor(CORAL);
            g.setStroke(new BasicStroke(2.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            int angle = (int) ((System.currentTimeMillis() / 8) % 360);
            g.drawArc((int) (x + width / 2 - 17), (int) (y + height / 2 - 42), 34, 34, angle, 245);
        }

        private void paintMetadata(Graphics2D g, ImageCatalog.ImageRecord image, BufferedImage picture,
                                   int orientation, double x, double y, double width, double height) {
            int heightOverlay = 76;
            g.setPaint(new GradientPaint(0, (float) (y + height - heightOverlay), new Color(0x00202129, true),
                    0, (float) (y + height), new Color(0xc0202129, true)));
            g.fill(new RoundRectangle2D.Double(x, y + height - heightOverlay, width, heightOverlay, 28, 28));
            g.setColor(Color.WHITE);
            g.setFont(new Font("Dialog", Font.BOLD, 13));
            g.drawString(shortText(image.relativePath.getFileName().toString(), 60), (int) x + 24, (int) (y + height - 48));
            g.setColor(new Color(0xcbd0d9));
            g.setFont(new Font("Dialog", Font.PLAIN, 10));
            g.drawString(shortText(image.relativePath.toString(), 72), (int) x + 24, (int) (y + height - 31));
            g.setColor(new Color(0xcbd0d9));
            g.setFont(new Font("Dialog", Font.PLAIN, 11));
            g.drawString(formatBytes(image.size) + "   ·   "
                            + ImageCatalog.displayWidth(picture, orientation) + " × "
                            + ImageCatalog.displayHeight(picture, orientation),
                    (int) x + 24, (int) (y + height - 13));
        }

        private void paintDecisionStamp(Graphics2D g, double x, double y, double width, ImageCatalog.Side side) {
            Color color = side == ImageCatalog.Side.LEFT ? VIOLET : GREEN;
            int stampX = side == ImageCatalog.Side.LEFT ? (int) x + 24 : (int) (x + width - 122);
            g.setColor(new Color(color.getRed(), color.getGreen(), color.getBlue(), 225));
            g.setStroke(new BasicStroke(3));
            g.draw(new RoundRectangle2D.Double(stampX, y + 25, 98, 38, 12, 12));
            g.setFont(new Font("Dialog", Font.BOLD, 19));
            drawCentered(g, side.name(), stampX, y + 25, 98, 38);
        }

        private void paintHeart(Graphics2D g, double x, double y, int size, boolean liked) {
            g.setColor(new Color(0x1d000000, true));
            g.fillOval((int) x, (int) y + 3, size, size);
            g.setColor(new Color(0xfffffdfc));
            g.fillOval((int) x, (int) y, size, size);
            g.setColor(new Color(0xebe7e4));
            g.drawOval((int) x, (int) y, size, size);
            Path2D heart = heartPath(x + size * .24, y + size * .22, size * .52, size * .56);
            if (liked) {
                g.setColor(CORAL);
                g.fill(heart);
            } else {
                g.setColor(CORAL);
                g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.draw(heart);
            }
        }

        private void paintFooter(Graphics2D g) {
            if (source == null || images.isEmpty()) return;
            g.setColor(new Color(0x8d8790));
            g.setFont(new Font("Dialog", Font.PLAIN, 11));
            drawCentered(g, "Drag left or right to sort     ·     Tap the heart to save a favorite     ·     Double-click to enlarge",
                    150, BASE_HEIGHT - 29, BASE_WIDTH - 300, 20);
        }

        private void paintInfoCard(Graphics2D g) {
            if (status == null || status.isBlank()) return;
            int width = 620;
            int height = 42;
            int x = (BASE_WIDTH - width) / 2;
            int y = 742;
            rounded(g, x, y + 3, width, height, 14, new Color(0x14201a18, true));
            rounded(g, x, y, width, height, 14, SURFACE);
            g.setColor(LINE);
            g.setStroke(new BasicStroke(1));
            g.draw(new RoundRectangle2D.Double(x + .5, y + .5, width - 1, height - 1, 14, 14));
            rounded(g, x + 10, y + 7, 28, 28, 9, new Color(0xf0f0ff));
            g.setColor(VIOLET);
            g.setStroke(new BasicStroke(1.5f));
            g.drawOval(x + 17, y + 14, 14, 14);
            g.setFont(new Font("Dialog", Font.BOLD, 10));
            drawCentered(g, "i", x + 17, y + 13, 14, 16);

            g.setFont(new Font("Dialog", Font.PLAIN, 12));
            g.setColor(INK);
            String shown = fitText(status, g.getFontMetrics(), width - 62);
            FontMetrics metrics = g.getFontMetrics();
            float baseline = (float) (y + (height - metrics.getHeight()) / 2.0 + metrics.getAscent());
            g.drawString(shown, x + 50, baseline);
        }

        private String fitText(String text, FontMetrics metrics, int width) {
            if (metrics.stringWidth(text) <= width) return text;
            String shortened = text;
            while (!shortened.isEmpty() && metrics.stringWidth(shortened + "…") > width) {
                shortened = shortened.substring(0, shortened.length() - 1);
            }
            return shortened.stripTrailing() + "…";
        }

        private void paintBrandMark(Graphics2D g, double x, double y, double size) {
            if (appIcon != null) g.drawImage(appIcon, (int) x, (int) y, (int) size, (int) size, null);
        }

        private void inspectCurrent() {
            if (swipeBusy) return;
            ImageCatalog.ImageRecord image = current();
            ImagePreloader.Loaded loaded = image == null ? null : preloader.get(image.id);
            if (loaded == null) return;
            JDialog dialog = new JDialog(PiclrWindow.this, image.relativePath.toString(), true);
            dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
            int width = ImageCatalog.displayWidth(loaded.image(), loaded.orientation());
            int height = ImageCatalog.displayHeight(loaded.image(), loaded.orientation());
            JPanel imageView = new JPanel() {
                @Override protected void paintComponent(Graphics raw) {
                    super.paintComponent(raw);
                    Graphics2D g = (Graphics2D) raw.create();
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    ImageCatalog.drawOriented(g, loaded.image(), loaded.orientation(), 0, 0, width, height);
                    g.dispose();
                }
            };
            imageView.setPreferredSize(new Dimension(width, height));
            JScrollPane scroll = new JScrollPane(imageView);
            dialog.setContentPane(scroll);
            dialog.setSize(Math.min(1100, width + 40), Math.min(850, height + 60));
            dialog.setLocationRelativeTo(PiclrWindow.this);
            dialog.setVisible(true);
        }

        private void drawTransferIcon(Graphics2D g, int tileX, int tileY, boolean outgoing, Color color) {
            int iconSize = 20;
            int x = tileX + (38 - iconSize) / 2;
            int y = tileY + (38 - iconSize) / 2;
            int center = x + iconSize / 2;
            g.setColor(color);
            g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.drawLine(x + 3, y + 10, x + 3, y + 18);
            g.drawLine(x + 3, y + 18, x + 17, y + 18);
            g.drawLine(x + 17, y + 18, x + 17, y + 10);
            if (outgoing) {
                g.drawLine(center, y + 15, center, y + 4);
                g.drawLine(center, y + 4, center - 3, y + 7);
                g.drawLine(center, y + 4, center + 3, y + 7);
            } else {
                g.drawLine(center, y + 2, center, y + 14);
                g.drawLine(center, y + 14, center - 3, y + 11);
                g.drawLine(center, y + 14, center + 3, y + 11);
            }
        }

        private void drawCentered(Graphics2D g, String text, double x, double y, double width, double height) {
            FontMetrics fm = g.getFontMetrics();
            g.drawString(text, (float) (x + (width - fm.stringWidth(text)) / 2),
                    (float) (y + (height - fm.getHeight()) / 2 + fm.getAscent()));
        }

        private void drawWrappedCentered(Graphics2D g, String text, int x, int y, int width, int lineHeight) {
            String[] words = text.split(" ");
            List<String> lines = new ArrayList<>();
            String line = "";
            for (String word : words) {
                String candidate = line.isEmpty() ? word : line + " " + word;
                if (g.getFontMetrics().stringWidth(candidate) > width && !line.isEmpty()) {
                    lines.add(line);
                    line = word;
                } else line = candidate;
            }
            if (!line.isEmpty()) lines.add(line);
            int top = y - lines.size() * lineHeight / 2 + lineHeight / 2;
            for (int i = 0; i < lines.size(); i++) drawCentered(g, lines.get(i), x, top + i * lineHeight, width, lineHeight);
        }

        private void rounded(Graphics2D g, double x, double y, double width, double height, double radius, Color color) {
            g.setColor(color);
            g.fill(new RoundRectangle2D.Double(x, y, width, height, radius, radius));
        }

        private Path2D heartPath(double x, double y, double width, double height) {
            Path2D path = new Path2D.Double();
            path.moveTo(x + width / 2, y + height);
            path.curveTo(x + width * .36, y + height * .78, x, y + height * .48, x, y + height * .27);
            path.curveTo(x, y - height * .04, x + width * .34, y - height * .10, x + width / 2, y + height * .22);
            path.curveTo(x + width * .66, y - height * .10, x + width, y - height * .04, x + width, y + height * .27);
            path.curveTo(x + width, y + height * .48, x + width * .64, y + height * .78, x + width / 2, y + height);
            path.closePath();
            return path;
        }
    }

    private record PointLogical(double x, double y) {}

    @SuppressWarnings("serial")
    private static class Rectangle extends java.awt.Rectangle {
        Rectangle(int x, int y, int width, int height) { super(x, y, width, height); }
        @Override public boolean contains(double x, double y) { return super.contains(x, y); }
    }

    @SuppressWarnings("serial")
    private static class ActionButton extends javax.swing.JButton {
        private final boolean primary;
        ActionButton(String text, boolean primary) {
            super(text);
            this.primary = primary;
            setFont(new Font("Dialog", Font.BOLD, 13));
            setForeground(primary ? Color.WHITE : INK);
            setFocusPainted(false);
            setBorderPainted(false);
            setContentAreaFilled(false);
            setOpaque(false);
            setPreferredSize(new Dimension(primary ? 138 : 104, 42));
        }
        @Override protected void paintComponent(Graphics raw) {
            Graphics2D g = (Graphics2D) raw.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            Color fill = primary ? CORAL : SURFACE;
            if (!isEnabled()) fill = primary ? new Color(0xe7a5a6) : new Color(0xf4f1ef);
            if (getModel().isRollover()) fill = primary ? CORAL.darker() : new Color(0xf6f2f0);
            g.setColor(fill);
            g.fill(new RoundRectangle2D.Double(0, 0, getWidth(), getHeight(), 16, 16));
            if (!primary) { g.setColor(LINE); g.draw(new RoundRectangle2D.Double(.5, .5, getWidth()-1, getHeight()-1, 16, 16)); }
            g.setColor(getForeground());
            FontMetrics fm = g.getFontMetrics(getFont());
            g.setFont(getFont());
            String text = getText();
            g.drawString(text, (getWidth()-fm.stringWidth(text))/2, (getHeight()-fm.getHeight())/2+fm.getAscent());
            g.dispose();
        }
    }
}
