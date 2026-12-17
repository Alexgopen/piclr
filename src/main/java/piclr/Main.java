package piclr;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import java.awt.Image;
import java.awt.Taskbar;
import java.io.InputStream;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        System.setProperty("awtAppClassName", "piclr-Main");
        DesktopIntegration.installLinuxRegistration();
        Image icon = readIcon();
        if (icon != null && Taskbar.isTaskbarSupported()) {
            try {
                Taskbar taskbar = Taskbar.getTaskbar();
                if (taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) taskbar.setIconImage(icon);
            } catch (UnsupportedOperationException ignored) { }
        }
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
        catch (Exception ignored) { }
        SwingUtilities.invokeLater(() -> new PiclrWindow(icon).setVisible(true));
    }

    private static Image readIcon() {
        try (InputStream input = Main.class.getResourceAsStream("/icons/icon.png")) {
            return input == null ? null : ImageIO.read(input);
        } catch (Exception ignored) { return null; }
    }
}
