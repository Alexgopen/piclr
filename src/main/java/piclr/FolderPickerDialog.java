package piclr;

import javax.swing.BorderFactory;
import javax.swing.DefaultListModel;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.SwingWorker;
import javax.swing.ListSelectionModel;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;

/** A small, app-styled folder browser used instead of the platform file chooser. */
@SuppressWarnings("serial")
final class FolderPickerDialog extends JDialog {
    private static final Color BACKGROUND = new Color(0xf5f3f1);
    private static final Color SURFACE = new Color(0xfffdfc);
    private static final Color INK = new Color(0x24232a);
    private static final Color MUTED = new Color(0x85818a);
    private static final Color LINE = new Color(0xe8e4e1);
    private static final Color CORAL = new Color(0xf06468);
    private static final Color VIOLET = new Color(0x7778e8);

    private enum Mode { SOURCE, TARGET }

    record TargetChoice(Path parent, String folderName) {}

    private final Mode mode;
    private final String initialFolderName;
    private final DefaultListModel<Path> folders = new DefaultListModel<>();
    private final JList<Path> folderList = new JList<>(folders);
    private final JTextField locationField = new JTextField();
    private final JTextField folderNameField = new JTextField();
    private final JLabel statusLabel = new JLabel("Choose a folder and open it, then select it.");
    private final JLabel listTitle = new JLabel("FOLDERS");
    private final PickerButton backButton = new PickerButton("← Back", false);
    private final PickerButton upButton = new PickerButton("↑ Up", false);
    private final PickerButton homeButton = new PickerButton("Home", false);
    private final PickerButton computerButton = new PickerButton("Computer", false);
    private final PickerButton openButton = new PickerButton("Open selected", false);
    private final PickerButton cancelButton = new PickerButton("Cancel", false);
    private final PickerButton chooseButton;

    private final List<Path> history = new ArrayList<>();
    private int historyIndex = -1;
    private Path currentPath;
    private Path selectedSource;
    private TargetChoice selectedTarget;
    private SwingWorker<List<Path>, Void> listingWorker;
    private long listingGeneration;
    private boolean loading;

    static Path chooseSource(Window owner, Path start) {
        FolderPickerDialog dialog = new FolderPickerDialog(owner, Mode.SOURCE, start, "");
        dialog.setVisible(true);
        return dialog.selectedSource;
    }

    static TargetChoice chooseTarget(Window owner, Path start, String defaultName) {
        FolderPickerDialog dialog = new FolderPickerDialog(owner, Mode.TARGET, start, defaultName);
        dialog.setVisible(true);
        return dialog.selectedTarget;
    }

    private FolderPickerDialog(Window owner, Mode mode, Path start, String defaultName) {
        super(owner, mode == Mode.SOURCE ? "Choose source folder" : "Choose save location",
                ModalityType.APPLICATION_MODAL);
        this.mode = mode;
        initialFolderName = defaultName == null || defaultName.isBlank() ? "Sorted" : defaultName;
        chooseButton = new PickerButton(mode == Mode.SOURCE ? "Choose this folder" : "Use this location", true);
        if (owner != null) setIconImages(owner.getIconImages());
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setContentPane(buildContent());
        setSize(720, mode == Mode.SOURCE ? 590 : 650);
        setMinimumSize(new Dimension(640, 520));
        setLocationRelativeTo(owner);
        setResizable(true);
        installActions();
        Path initial = usableStart(start);
        loadLocation(initial, true);
    }

    private JPanel buildContent() {
        JPanel shell = new JPanel(new BorderLayout(0, 16));
        shell.setBackground(BACKGROUND);
        shell.setBorder(new EmptyBorder(24, 26, 22, 26));

        JPanel header = new JPanel();
        header.setOpaque(false);
        header.setLayout(new javax.swing.BoxLayout(header, javax.swing.BoxLayout.Y_AXIS));
        JLabel title = new JLabel(mode == Mode.SOURCE ? "Choose a source folder" : "Choose where to save");
        title.setFont(new Font("Dialog", Font.BOLD, 21));
        title.setForeground(INK);
        JLabel subtitle = new JLabel(mode == Mode.SOURCE
                ? "Pick the folder that contains the photos you want to sort."
                : "Pick a location and name for the new folder.");
        subtitle.setFont(new Font("Dialog", Font.PLAIN, 12));
        subtitle.setForeground(MUTED);
        subtitle.setBorder(new EmptyBorder(5, 0, 0, 0));
        header.add(title);
        header.add(subtitle);
        shell.add(header, BorderLayout.NORTH);

        JPanel browser = new JPanel(new BorderLayout(0, 10));
        browser.setOpaque(false);
        browser.add(buildNavigation(), BorderLayout.NORTH);
        browser.add(buildFolderList(), BorderLayout.CENTER);
        shell.add(browser, BorderLayout.CENTER);
        shell.add(buildFooter(), BorderLayout.SOUTH);
        return shell;
    }

    private JPanel buildNavigation() {
        JPanel navigation = new JPanel(new BorderLayout(0, 8));
        navigation.setOpaque(false);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
        buttons.setOpaque(false);
        buttons.add(backButton);
        buttons.add(upButton);
        buttons.add(homeButton);
        buttons.add(computerButton);
        navigation.add(buttons, BorderLayout.NORTH);

        locationField.setEditable(false);
        locationField.setFocusable(true);
        locationField.setFont(new Font("Dialog", Font.PLAIN, 12));
        locationField.setForeground(INK);
        locationField.setBackground(SURFACE);
        locationField.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(LINE), new EmptyBorder(9, 11, 9, 11)));
        locationField.setPreferredSize(new Dimension(1, 38));
        navigation.add(locationField, BorderLayout.CENTER);
        return navigation;
    }

    private JPanel buildFolderList() {
        JPanel card = new JPanel(new BorderLayout(0, 8));
        card.setBackground(SURFACE);
        card.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(LINE),
                new EmptyBorder(13, 13, 11, 13)));
        listTitle.setFont(new Font("Dialog", Font.BOLD, 10));
        listTitle.setForeground(MUTED);
        card.add(listTitle, BorderLayout.NORTH);

        folderList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        folderList.setBackground(SURFACE);
        folderList.setSelectionBackground(new Color(0xfff0ee));
        folderList.setSelectionForeground(INK);
        folderList.setCellRenderer((list, value, index, selected, focused) -> new FolderRow(value, selected));
        folderList.setFixedCellHeight(44);
        folderList.setFocusable(true);
        folderList.addListSelectionListener(event -> {
            if (event.getValueIsAdjusting()) return;
            updateButtons();
            updateSelectionStatus();
        });
        folderList.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) {
                if (event.getClickCount() == 2) openSelected();
            }
        });
        folderList.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "open-folder");
        folderList.getActionMap().put("open-folder", new javax.swing.AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent event) { openSelected(); }
        });

        JScrollPane scroll = new JScrollPane(folderList);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getViewport().setBackground(SURFACE);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        card.add(scroll, BorderLayout.CENTER);
        return card;
    }

    private JPanel buildFooter() {
        JPanel footer = new JPanel(new BorderLayout(0, 12));
        footer.setOpaque(false);
        JPanel fields = new JPanel(new BorderLayout(0, 6));
        fields.setOpaque(false);
        if (mode == Mode.TARGET) {
            JLabel label = new JLabel("NEW FOLDER NAME");
            label.setFont(new Font("Dialog", Font.BOLD, 10));
            label.setForeground(MUTED);
            folderNameField.setText(initialFolderName);
            folderNameField.setFont(new Font("Dialog", Font.PLAIN, 13));
            folderNameField.setForeground(INK);
            folderNameField.setBackground(SURFACE);
            folderNameField.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(LINE), new EmptyBorder(8, 11, 8, 11)));
            fields.add(label, BorderLayout.NORTH);
            fields.add(folderNameField, BorderLayout.CENTER);
        }

        JPanel bottom = new JPanel(new BorderLayout(0, 11));
        bottom.setOpaque(false);
        statusLabel.setFont(new Font("Dialog", Font.PLAIN, 11));
        statusLabel.setForeground(MUTED);
        bottom.add(statusLabel, BorderLayout.NORTH);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.setOpaque(false);
        actions.add(openButton);
        actions.add(cancelButton);
        actions.add(chooseButton);
        bottom.add(actions, BorderLayout.SOUTH);

        footer.add(fields, BorderLayout.NORTH);
        footer.add(bottom, BorderLayout.SOUTH);
        openButton.addActionListener(event -> openSelected());
        cancelButton.addActionListener(event -> dispose());
        chooseButton.addActionListener(event -> accept());
        return footer;
    }

    private void installActions() {
        backButton.addActionListener(event -> goBack());
        upButton.addActionListener(event -> {
            if (currentPath != null && currentPath.getParent() != null) navigate(currentPath.getParent());
        });
        homeButton.addActionListener(event -> navigate(homeDirectory()));
        computerButton.addActionListener(event -> navigateComputer());
        getRootPane().setDefaultButton(chooseButton);
        getRootPane().registerKeyboardAction(event -> dispose(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), javax.swing.JComponent.WHEN_IN_FOCUSED_WINDOW);
    }

    private void navigate(Path path) {
        if (path == null) return;
        if (historyIndex + 1 < history.size()) history.subList(historyIndex + 1, history.size()).clear();
        history.add(path);
        historyIndex = history.size() - 1;
        loadLocation(path, false);
    }

    private void navigateComputer() {
        if (historyIndex + 1 < history.size()) history.subList(historyIndex + 1, history.size()).clear();
        history.add(null);
        historyIndex = history.size() - 1;
        loadLocation(null, false);
    }

    private void goBack() {
        if (historyIndex <= 0) return;
        historyIndex--;
        loadLocation(history.get(historyIndex), false);
    }

    private void loadLocation(Path requested, boolean initial) {
        if (listingWorker != null) listingWorker.cancel(true);
        long generation = ++listingGeneration;
        folders.clear();
        currentPath = requested;
        loading = true;
        statusLabel.setForeground(MUTED);
        statusLabel.setText("Loading folders…");

        if (requested == null) {
            locationField.setText("This PC");
            listTitle.setText("DRIVES AND LOCATIONS");
        } else {
            try {
                BasicFileAttributes attributes = Files.readAttributes(requested, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
                    throw new IOException("Choose a real folder, not a shortcut or file.");
                }
                currentPath = requested.toRealPath();
                locationField.setText(currentPath.toString());
                locationField.setToolTipText(currentPath.toString());
                listTitle.setText("FOLDERS IN THIS LOCATION");
            } catch (IOException error) {
                currentPath = null;
                locationField.setText("This PC");
                listTitle.setText("DRIVES AND LOCATIONS");
                statusLabel.setForeground(CORAL);
                statusLabel.setText(error.getMessage());
            }
        }
        updateButtons();
        if (requested != null && currentPath == null) {
            loading = false;
            updateButtons();
            return;
        }

        Path location = currentPath;
        listingWorker = new SwingWorker<>() {
            @Override protected List<Path> doInBackground() throws IOException {
                if (location == null) {
                    List<Path> roots = new ArrayList<>();
                    FileSystems.getDefault().getRootDirectories().forEach(roots::add);
                    return roots;
                }
                List<Path> result = new ArrayList<>();
                try (DirectoryStream<Path> children = Files.newDirectoryStream(location)) {
                    for (Path child : children) {
                        if (isCancelled()) break;
                        try {
                            BasicFileAttributes attributes = Files.readAttributes(child, BasicFileAttributes.class,
                                    LinkOption.NOFOLLOW_LINKS);
                            if (attributes.isDirectory() && !attributes.isSymbolicLink() && !Files.isHidden(child)) {
                                result.add(child);
                            }
                        } catch (IOException ignored) { }
                    }
                }
                result.sort(Comparator.comparing(FolderPickerDialog::displayName,
                        String.CASE_INSENSITIVE_ORDER).thenComparing(Path::toString));
                return result;
            }

            @Override protected void done() {
                if (generation != listingGeneration) return;
                loading = false;
                try {
                    for (Path folder : get()) folders.addElement(folder);
                    statusLabel.setForeground(MUTED);
                    statusLabel.setText(folders.isEmpty() ? "No folders here."
                            : "Click a folder to select it. Double-click or Open selected to browse.");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    statusLabel.setForeground(CORAL);
                    statusLabel.setText("Folder list was interrupted. Try again.");
                } catch (ExecutionException error) {
                    statusLabel.setForeground(CORAL);
                    statusLabel.setText("This location can't be opened. Choose another folder.");
                }
                updateButtons();
                updateSelectionStatus();
            }
        };
        listingWorker.execute();
        if (initial) {
            history.clear();
            history.add(requested);
            historyIndex = 0;
            updateButtons();
        }
    }

    private void updateButtons() {
        backButton.setEnabled(!loading && historyIndex > 0);
        upButton.setEnabled(!loading && currentPath != null && currentPath.getParent() != null);
        homeButton.setEnabled(!loading);
        computerButton.setEnabled(!loading);
        openButton.setEnabled(!loading && folderList.getSelectedValue() != null);
        Path selected = folderList.getSelectedValue();
        chooseButton.setEnabled(!loading && (currentPath != null || selected != null));
        chooseButton.setText(selected == null
                ? (mode == Mode.SOURCE ? "Choose this folder" : "Use this location")
                : (mode == Mode.SOURCE ? "Choose selected folder" : "Use selected folder"));
    }

    private void updateSelectionStatus() {
        if (loading) return;
        Path selected = folderList.getSelectedValue();
        if (selected != null) {
            statusLabel.setForeground(MUTED);
            statusLabel.setText((mode == Mode.SOURCE ? "Selected source: " : "Save inside: ")
                    + compactPath(selected));
            statusLabel.setToolTipText(selected.toString());
        } else {
            statusLabel.setToolTipText(null);
            statusLabel.setForeground(MUTED);
            statusLabel.setText(currentPath == null
                    ? "Select a drive or location."
                    : folders.isEmpty() ? "No folders here."
                    : "Click a folder to select it. Double-click or Open selected to browse.");
        }
    }

    private void openSelected() {
        Path selected = folderList.getSelectedValue();
        if (selected != null) navigate(selected);
    }

    private void accept() {
        if (loading) return;
        Path desired = folderList.getSelectedValue() == null ? currentPath : folderList.getSelectedValue();
        if (desired == null) return;
        try {
            BasicFileAttributes attributes = Files.readAttributes(desired, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
                throw new IOException("That folder is no longer available. Choose another folder.");
            }
            desired = desired.toRealPath();
        } catch (IOException error) {
            statusLabel.setForeground(CORAL);
            statusLabel.setText(error.getMessage());
            return;
        }
        if (mode == Mode.SOURCE) {
            selectedSource = desired;
            dispose();
            return;
        }

        String name = folderNameField.getText() == null ? "" : folderNameField.getText().strip();
        try {
            Path namePath = Path.of(name);
            if (name.isEmpty() || name.equals(".") || name.equals("..") || namePath.isAbsolute()
                    || namePath.getNameCount() != 1 || !namePath.getFileName().toString().equals(name)) {
                throw new InvalidPathException(name, "Enter a folder name without path separators.");
            }
            Path newFolder = desired.resolve(name).normalize();
            if (!newFolder.startsWith(desired)) throw new InvalidPathException(name, "Folder name is outside this location.");
            if (Files.exists(newFolder, LinkOption.NOFOLLOW_LINKS)) {
                statusLabel.setForeground(CORAL);
                statusLabel.setText("That folder already exists. Choose a different name.");
                folderNameField.requestFocusInWindow();
                return;
            }
            selectedTarget = new TargetChoice(desired, name);
            dispose();
        } catch (InvalidPathException error) {
            statusLabel.setForeground(CORAL);
            statusLabel.setText("Enter a valid folder name without path separators.");
            folderNameField.requestFocusInWindow();
        }
    }

    private static Path usableStart(Path preferred) {
        if (preferred != null) {
            try {
                Path real = preferred.toRealPath();
                BasicFileAttributes attributes = Files.readAttributes(real, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attributes.isDirectory() && !attributes.isSymbolicLink()) return real;
            } catch (IOException ignored) { }
        }
        Path home = homeDirectory();
        return Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS) ? home
                : FileSystems.getDefault().getRootDirectories().iterator().next();
    }

    private static Path homeDirectory() {
        Path home = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        try { return home.toRealPath(); }
        catch (IOException ignored) { return home; }
    }

    private static String displayName(Path path) {
        Path name = path.getFileName();
        return name == null ? path.toString() : name.toString();
    }

    private static String compactPath(Path path) {
        String value = path.toString();
        return value.length() <= 72 ? value : "…" + value.substring(value.length() - 71);
    }

    @SuppressWarnings("serial")
    private static final class FolderRow extends JPanel implements javax.swing.ListCellRenderer<Path> {
        private final JLabel name = new JLabel();
        private final JLabel arrow = new JLabel("›");
        private boolean selected;

        FolderRow(Path initial, boolean selected) {
            super(new BorderLayout(10, 0));
            setOpaque(false);
            setBorder(new EmptyBorder(5, 9, 5, 9));
            FolderGlyph glyph = new FolderGlyph();
            add(glyph, BorderLayout.WEST);
            name.setFont(new Font("Dialog", Font.PLAIN, 13));
            name.setForeground(INK);
            add(name, BorderLayout.CENTER);
            arrow.setFont(new Font("Dialog", Font.PLAIN, 18));
            arrow.setForeground(MUTED);
            add(arrow, BorderLayout.EAST);
            this.selected = selected;
            name.setText(displayName(initial));
        }

        @Override public Component getListCellRendererComponent(JList<? extends Path> list, Path value, int index,
                                                                 boolean isSelected, boolean cellHasFocus) {
            selected = isSelected;
            name.setText(displayName(value));
            name.setForeground(INK);
            arrow.setForeground(isSelected ? CORAL : MUTED);
            return this;
        }

        @Override protected void paintComponent(Graphics raw) {
            if (selected) {
                Graphics2D g = (Graphics2D) raw.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(new Color(0xfff0ee));
                g.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
                g.dispose();
            }
            super.paintComponent(raw);
        }
    }

    @SuppressWarnings("serial")
    private static final class FolderGlyph extends JPanel {
        FolderGlyph() {
            setOpaque(false);
            setPreferredSize(new Dimension(24, 24));
        }

        @Override protected void paintComponent(Graphics raw) {
            Graphics2D g = (Graphics2D) raw.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(0xffe9e5));
            g.fillRoundRect(0, 0, 24, 24, 7, 7);
            g.setColor(CORAL);
            g.setStroke(new java.awt.BasicStroke(1.5f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
            g.drawRoundRect(5, 8, 14, 10, 2, 2);
            g.drawLine(6, 8, 10, 8);
            g.drawLine(8, 6, 12, 6);
            g.drawLine(12, 6, 14, 8);
            g.dispose();
        }
    }

    @SuppressWarnings("serial")
    private static final class PickerButton extends javax.swing.JButton {
        private final boolean primary;

        PickerButton(String text, boolean primary) {
            super(text);
            this.primary = primary;
            setFont(new Font("Dialog", Font.BOLD, 12));
            setForeground(primary ? Color.WHITE : INK);
            setFocusPainted(false);
            setBorderPainted(false);
            setContentAreaFilled(false);
            setOpaque(false);
            setRolloverEnabled(true);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setBorder(new EmptyBorder(9, 13, 9, 13));
        }

        @Override protected void paintComponent(Graphics raw) {
            Graphics2D g = (Graphics2D) raw.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            Color fill = primary ? CORAL : SURFACE;
            if (!isEnabled()) fill = primary ? new Color(0xe7a5a6) : new Color(0xf4f1ef);
            else if (getModel().isRollover()) fill = primary ? CORAL.darker() : new Color(0xf6f2f0);
            g.setColor(fill);
            g.fillRoundRect(0, 0, getWidth(), getHeight(), 14, 14);
            if (!primary) {
                g.setColor(LINE);
                g.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 14, 14);
            }
            g.dispose();
            super.paintComponent(raw);
        }
    }
}
