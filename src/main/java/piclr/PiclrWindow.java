package piclr;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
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
    private String status = "Choose a source folder and PICLR will bring photos here.";
    private String applyError;
    private String recoveryId;
    private boolean scanning;
    private boolean applyPreparing;
    private boolean applying;
    private boolean swipeBusy;
    private boolean pointerDown;
    private double pointerStartX;
    private double pointerStartY;
    private double swipeOffset;
    private double swipeAlpha = 1.0;
    private ImageCatalog.Side swipeSide;
    private Timer swipeTimer;
    private Timer loadingTimer;
    private long swipeStarted;
    private boolean likedBeforeSwipe;
    private int lastCursorForPreload = -1;
    private Path lastSourceForPreload;

    PiclrWindow(Image icon) {
        super("PICLR");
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
        if (scanning || applying || applyPreparing) return;
        if (destinationLease != null) {
            showStatus("Finish this Target before choosing a different Source.");
            return;
        }
        JFileChooser chooser = new JFileChooser(source == null ? null : source.toFile());
        chooser.setDialogTitle("Choose the folder with your photos");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setAcceptAllFileFilterUsed(false);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path selected = chooser.getSelectedFile().toPath();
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
        if (scanning || applying || applyPreparing) return;
        if (destinationLease != null) {
            showStatus("This Target was created for the current sorting session and is locked.");
            return;
        }
        JFileChooser chooser = new JFileChooser(target == null ? (source == null ? null : source.toFile()) : target.getParent().toFile());
        chooser.setDialogTitle("Choose where to create the new folder");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setAcceptAllFileFilterUsed(false);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        Path parent = chooser.getSelectedFile().toPath();
        String defaultName = target == null || target.getFileName() == null ? "Sorted" : target.getFileName().toString();
        String name = javax.swing.JOptionPane.showInputDialog(this,
                "Name the new folder PICLR will create:", defaultName);
        if (name == null) return;
        name = name.strip();
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\")) {
            showStatus("Enter a simple folder name without path separators.");
            return;
        }
        target = parent.resolve(name).toAbsolutePath().normalize();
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
        if (image == null || scanning || applyPreparing || swipeBusy || preloader.get(image.id) == null) {
            if (image != null && preloader.get(image.id) == null) showStatus("Wait for this photo to finish loading.");
            return;
        }
        swipeBusy = true;
        swipeSide = side;
        swipeOffset = 0;
        swipeAlpha = 1;
        swipeStarted = System.nanoTime();
        likedBeforeSwipe = image.liked;
        if (swipeTimer != null) swipeTimer.stop();
        swipeTimer = new Timer(16, event -> {
            double elapsed = (System.nanoTime() - swipeStarted) / 1_000_000.0;
            double t = Math.min(1.0, elapsed / 340.0);
            double eased = 1 - Math.pow(1 - t, 3);
            swipeOffset = (side == ImageCatalog.Side.LEFT ? -1 : 1) * eased * 560;
            swipeAlpha = 1 - eased;
            canvas.repaint();
            if (t >= 1) {
                swipeTimer.stop();
                stage(image, side, likedBeforeSwipe);
                swipeBusy = false;
                canvas.repaint();
            }
        });
        swipeTimer.start();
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
        if (next >= 0) cursor = next;
        showStatus(side == ImageCatalog.Side.LEFT ? "Saved for Left." : "Saved for Right.");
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
            paintToast(g);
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
            if (targetControl) drawCalendar(g, rect.x + 20, rect.y + 18, VIOLET);
            else drawFolder(g, rect.x + 20, rect.y + 18, CORAL);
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
            g.setFont(new Font("Dialog", Font.BOLD, 13));
            g.setColor(new Color(0x69636d));
            ImageCatalog.ImageRecord image = current();
            String progress = image == null
                    ? (source == null ? "Choose a source folder to begin" : images.isEmpty() ? "No photos to review" : "All photos are being saved")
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
            g.setColor(new Color(0x1b171b18, true));
            g.fill(new RoundRectangle2D.Double(cardX, cardY + 12, cardWidth, cardHeight, 30, 30));

            Graphics2D content = (Graphics2D) g.create();
            if (swipeBusy) {
                content.translate(swipeOffset, 0);
                content.setComposite(java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER,
                        (float) Math.max(0, Math.min(1, swipeAlpha))));
            }
            rounded(content, cardX, cardY, cardWidth, cardHeight, 28, CARD);
            ImageCatalog.ImageRecord image = current();
            ImagePreloader.Loaded loaded = image == null ? null : preloader.get(image.id);
            if (loaded != null) {
                BufferedImage picture = loaded.image();
                double inset = 22;
                double availableW = cardWidth - inset * 2;
                double availableH = cardHeight - inset * 2;
                double fit = Math.min(availableW / picture.getWidth(), availableH / picture.getHeight());
                int drawW = (int) Math.round(picture.getWidth() * fit);
                int drawH = (int) Math.round(picture.getHeight() * fit);
                int drawX = (int) (cardX + (cardWidth - drawW) / 2);
                int drawY = (int) (cardY + (cardHeight - drawH) / 2);
                content.drawImage(picture, drawX, drawY, drawW, drawH, null);
                paintMetadata(content, image, picture, cardX, cardY, cardWidth, cardHeight);
                paintHeart(content, cardX + cardWidth - 68, cardY + cardHeight - 68, 50, image.liked);
                heartButton = new Rectangle((int) (cardX + cardWidth - 78), (int) (cardY + cardHeight - 78), 70, 70);
                if (image.decision != null) paintDecisionStamp(content, cardX, cardY, cardWidth, image.decision);
            } else if (image != null && image.loadError != null) {
                paintEmpty(content, cardX, cardY, cardWidth, cardHeight, "This photo couldn't be shown.", shortText(image.loadError, 55), true);
                heartButton = null;
            } else if (source == null || images.isEmpty()) {
                paintEmpty(content, cardX, cardY, cardWidth, cardHeight,
                        source == null ? "One image at a time." : "No supported photos found.",
                        source == null ? "Choose a source folder and PICLR will bring them here." : "Choose a folder with JPEG, PNG, GIF, or BMP photos.", false);
                heartButton = null;
            } else {
                paintLoading(content, cardX, cardY, cardWidth, cardHeight);
                heartButton = null;
            }
            content.dispose();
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
                                   double x, double y, double width, double height) {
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
            g.drawString(formatBytes(image.size) + "   ·   " + picture.getWidth() + " × " + picture.getHeight(),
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
            g.setColor(new Color(0x8d8790));
            g.setFont(new Font("Dialog", Font.PLAIN, 11));
            drawCentered(g, "Drag left or right to sort     ·     Tap the heart to save a favorite     ·     Double-click to enlarge",
                    150, BASE_HEIGHT - 29, BASE_WIDTH - 300, 20);
        }

        private void paintToast(Graphics2D g) {
            if (status == null || status.isBlank()) return;
            String shown = shortText(status, 110);
            int width = Math.min(690, Math.max(220, g.getFontMetrics(new Font("Dialog", Font.PLAIN, 12)).stringWidth(shown) + 44));
            int x = (BASE_WIDTH - width) / 2;
            int y = BASE_HEIGHT - 74;
            rounded(g, x, y, width, 34, 15, new Color(0xf2ffffff, true));
            g.setColor(new Color(0x1c1a20));
            g.setFont(new Font("Dialog", Font.PLAIN, 12));
            drawCentered(g, shown, x + 10, y, width - 20, 34);
        }

        private void paintBrandMark(Graphics2D g, double x, double y, double size) {
            double scale = size / 27.0;
            Graphics2D mark = (Graphics2D) g.create();
            mark.translate(x, y);
            mark.scale(scale, scale);
            mark.rotate(Math.toRadians(-25), 9.5, 13.5);
            mark.setColor(CORAL);
            mark.fill(new RoundRectangle2D.Double(1, 3, 17, 21, 10, 10));
            mark.dispose();
            mark = (Graphics2D) g.create();
            mark.translate(x, y);
            mark.scale(scale, scale);
            mark.translate(18.5, 13.5);
            mark.rotate(Math.toRadians(25));
            mark.scale(.82, .82);
            mark.translate(-18.5, -13.5);
            mark.setColor(new Color(0xf5f3f1));
            mark.fill(new RoundRectangle2D.Double(10, 3, 17, 21, 10, 10));
            mark.setColor(VIOLET);
            mark.setStroke(new BasicStroke(2));
            mark.draw(new RoundRectangle2D.Double(10, 3, 17, 21, 10, 10));
            mark.dispose();
        }

        private void inspectCurrent() {
            ImageCatalog.ImageRecord image = current();
            ImagePreloader.Loaded loaded = image == null ? null : preloader.get(image.id);
            if (loaded == null) return;
            JDialog dialog = new JDialog(PiclrWindow.this, image.relativePath.toString(), true);
            dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
            javax.swing.JLabel label = new javax.swing.JLabel(new javax.swing.ImageIcon(loaded.image()));
            JScrollPane scroll = new JScrollPane(label);
            dialog.setContentPane(scroll);
            dialog.setSize(Math.min(1100, loaded.image().getWidth() + 40), Math.min(850, loaded.image().getHeight() + 60));
            dialog.setLocationRelativeTo(PiclrWindow.this);
            dialog.setVisible(true);
        }

        private void drawFolder(Graphics2D g, int x, int y, Color color) {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new RoundRectangle2D.Double(x, y + 2, 16, 12, 3, 3));
            g.drawLine(x + 1, y + 6, x + 15, y + 6);
            g.drawLine(x + 3, y + 2, x + 7, y + 2);
        }

        private void drawCalendar(Graphics2D g, int x, int y, Color color) {
            g.setColor(color);
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.drawRoundRect(x, y + 1, 15, 15, 3, 3);
            g.drawLine(x, y + 5, x + 15, y + 5);
            g.drawLine(x + 4, y - 1, x + 4, y + 3);
            g.drawLine(x + 11, y - 1, x + 11, y + 3);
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
