package piclr;

import java.io.InputStream;
import java.net.URI;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

final class DesktopIntegration {
    private DesktopIntegration() {}

    static void installLinuxRegistration() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")) return;
        try {
            Path dataHome = dataHome();
            Path iconTheme = dataHome.resolve("icons/hicolor");
            Path iconDir = iconTheme.resolve("512x512/apps");
            Files.createDirectories(iconDir);
            Path icon = iconDir.resolve("piclr.png");
            byte[] png;
            try (InputStream input = Main.class.getResourceAsStream("/icons/icon.png")) {
                if (input == null) return;
                png = input.readAllBytes();
            }
            boolean changed = !Files.exists(icon) || !java.util.Arrays.equals(Files.readAllBytes(icon), png);
            if (changed) writeAtomically(icon, png);

            Path project = projectRoot();
            if (project != null) {
                Path desktop = project.resolve("PICLR.desktop");
                if (Files.isRegularFile(desktop)) {
                    Path applications = dataHome.resolve("applications");
                    Files.createDirectories(applications);
                    Path registration = applications.resolve("com.piclr.desktop");
                    Path resolvedDesktop = desktop.toRealPath();
                    if (!Files.isSymbolicLink(registration)
                            || !Files.readSymbolicLink(registration).toAbsolutePath().normalize().equals(resolvedDesktop)) {
                        Path temporary = applications.resolve(".com.piclr-" + ProcessHandle.current().pid() + ".desktop");
                        Files.deleteIfExists(temporary);
                        Files.createSymbolicLink(temporary, resolvedDesktop);
                        try { Files.move(temporary, registration, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                        catch (AtomicMoveNotSupportedException error) { Files.move(temporary, registration, StandardCopyOption.REPLACE_EXISTING); }
                    }
                }
            }
            if (changed) refreshIconCache(iconTheme);
        } catch (Exception error) {
            System.err.println("PICLR could not refresh its desktop icon: " + error.getMessage());
        }
    }

    private static Path dataHome() {
        String xdg = System.getenv("XDG_DATA_HOME");
        if (xdg != null && !xdg.isBlank() && Path.of(xdg).isAbsolute()) return Path.of(xdg);
        return Path.of(System.getProperty("user.home"), ".local", "share");
    }

    private static Path projectRoot() {
        try {
            URI uri = Main.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            Path location = Path.of(uri).toAbsolutePath().normalize();
            Path cursor = Files.isDirectory(location) ? location : location.getParent();
            for (int i = 0; cursor != null && i < 6; i++, cursor = cursor.getParent()) {
                if (Files.isRegularFile(cursor.resolve("PICLR.desktop"))) return cursor;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static void writeAtomically(Path destination, byte[] content) throws Exception {
        Path temporary = Files.createTempFile(destination.getParent(), ".piclr-icon-", ".tmp");
        try {
            Files.write(temporary, content);
            try { Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException error) { Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }

    private static void refreshIconCache(Path theme) {
        try {
            Process process = new ProcessBuilder("gtk-update-icon-cache", "--force", theme.toString())
                    .redirectErrorStream(true).start();
            if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (Exception ignored) { }
    }
}
