package piclr;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Dependency-free regression checks; all files are synthetic and temporary. */
public final class SmokeTest {
    private SmokeTest() {}

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("piclr-java-test-");
        try {
            testScanAndApplyInsideSource(work.resolve("sorting"));
            testExistingTargetRefused(work.resolve("existing"));
            testConcurrentTargetCreation(work.resolve("race"));
            testChangedSourceRefused(work.resolve("changed"));
            testSymlinkRejected(work.resolve("links"));
            System.out.println("PICLR Java checks passed.");
        } finally {
            deleteTree(work);
        }
    }

    private static void testScanAndApplyInsideSource(Path base) throws Exception {
        Path source = base.resolve("Source");
        Path album = source.resolve("holiday photos");
        Files.createDirectories(album);
        Path leftFile = album.resolve("same name.png");
        Path rightFile = source.resolve("same name.png");
        Path unicodeFile = source.resolve("café 🧡.png");
        Path untouched = source.resolve("unclassified.png");
        writeImage(leftFile, Color.RED);
        writeImage(rightFile, Color.BLUE);
        writeImage(unicodeFile, Color.PINK);
        writeImage(untouched, Color.GREEN);
        Files.writeString(source.resolve("active.svg"), "<svg/>");
        String leftHash = ImageCatalog.hashStandalone(leftFile);
        String rightHash = ImageCatalog.hashStandalone(rightFile);
        String unicodeHash = ImageCatalog.hashStandalone(unicodeFile);
        String untouchedHash = ImageCatalog.hashStandalone(untouched);

        ImageCatalog.ScanResult scan = ImageCatalog.scan(source, null);
        check(scan.images().size() == 4, "raster images are scanned and active SVG is ignored");
        ImageCatalog.ImageRecord left = find(scan.images(), "holiday photos/same name.png");
        ImageCatalog.ImageRecord right = find(scan.images(), "same name.png");
        ImageCatalog.ImageRecord unicode = find(scan.images(), "café 🧡.png");
        left.decision = ImageCatalog.Side.LEFT;
        right.decision = ImageCatalog.Side.RIGHT;
        right.liked = true;
        unicode.decision = ImageCatalog.Side.LEFT;
        left.sha256 = ImageCatalog.decode(scan.root(), left, scan.identity()).sha256();
        right.sha256 = ImageCatalog.decode(scan.root(), right, scan.identity()).sha256();
        unicode.sha256 = ImageCatalog.decode(scan.root(), unicode, scan.identity()).sha256();

        Path target = source.resolve("new target");
        SafeApply.Plan plan = SafeApply.prepare(scan.root(), scan.identity(), target, null,
                List.of(left, right, unicode), 1);
        check(!Files.exists(target), "staging and preflight do not create Target");
        check(ImageCatalog.hashStandalone(leftFile).equals(leftHash), "staging leaves source contents unchanged");

        SafeApply.Result result = SafeApply.apply(plan, base.resolve("state/journals"), null);
        check(result.success() && result.moved() == 3, "Apply moves the staged images");
        Path movedLeft = target.resolve("left/holiday photos/same name.png");
        Path movedRight = target.resolve("right/liked/same name.png");
        Path movedUnicode = target.resolve("left/café 🧡.png");
        check(ImageCatalog.hashStandalone(movedLeft).equals(leftHash), "left contents preserved");
        check(ImageCatalog.hashStandalone(movedRight).equals(rightHash), "right contents preserved");
        check(ImageCatalog.hashStandalone(movedUnicode).equals(unicodeHash), "Unicode filename and contents preserved");
        check(ImageCatalog.hashStandalone(untouched).equals(untouchedHash), "unclassified image stays in Source");
        check(!Files.exists(leftFile) && !Files.exists(rightFile), "classified source paths are moved");
        check(Files.isDirectory(target.resolve("left")) && Files.isDirectory(target.resolve("right")), "new buckets are created");

        Path journals = base.resolve("state/journals");
        Path journal = journals.resolve(result.journalId() + ".properties");
        java.util.Properties properties = new java.util.Properties();
        try (var input = Files.newInputStream(journal)) { properties.load(input); }
        Files.createLink(leftFile, movedLeft); // Simulates a crash after exclusive link creation.
        properties.setProperty("status", "partial");
        properties.setProperty("move.0.status", "linked-pending-source-removal");
        try (var output = Files.newOutputStream(journal)) { properties.store(output, "simulated crash after link creation"); }
        SafeApply.Result recovered = SafeApply.resume(journals, result.journalId(), null);
        check(recovered.success() && recovered.moved() == 3 && !Files.exists(leftFile),
                "recovery finishes a verified hard link before source removal");
    }

    private static void testExistingTargetRefused(Path base) throws Exception {
        Files.createDirectories(base);
        Path source = base.resolve("source");
        Files.createDirectory(source);
        Path file = source.resolve("photo.png");
        writeImage(file, Color.ORANGE);
        ImageCatalog.ScanResult scan = ImageCatalog.scan(source, null);
        ImageCatalog.ImageRecord item = scan.images().get(0);
        item.decision = ImageCatalog.Side.LEFT;
        item.sha256 = ImageCatalog.decode(scan.root(), item, scan.identity()).sha256();
        Path target = base.resolve("existing-target");
        Files.createDirectory(target);
        expect(FileAlreadyExistsException.class,
                () -> SafeApply.prepare(scan.root(), scan.identity(), target, null, List.of(item), 0),
                "existing Target is refused");
        check(Files.exists(file), "existing Target refusal leaves source intact");
    }

    private static void testConcurrentTargetCreation(Path base) throws Exception {
        Files.createDirectories(base);
        Path source = base.resolve("source");
        Files.createDirectory(source);
        Path file = source.resolve("photo.png");
        writeImage(file, Color.MAGENTA);
        String hash = ImageCatalog.hashStandalone(file);
        ImageCatalog.ScanResult scan = ImageCatalog.scan(source, null);
        ImageCatalog.ImageRecord item = scan.images().get(0);
        item.decision = ImageCatalog.Side.RIGHT;
        item.sha256 = ImageCatalog.decode(scan.root(), item, scan.identity()).sha256();
        Path target = base.resolve("new-target");
        SafeApply.Plan plan = SafeApply.prepare(scan.root(), scan.identity(), target, null, List.of(item), 0);
        Files.createDirectory(target); // Simulates another process winning the exclusive-create race.
        SafeApply.Result result = SafeApply.apply(plan, base.resolve("state/journals"), null);
        check(!result.success(), "concurrent Target creation is refused");
        check(ImageCatalog.hashStandalone(file).equals(hash), "race refusal preserves source contents");
        try (var children = Files.list(target)) { check(children.findAny().isEmpty(), "raced Target is not reused"); }
    }

    private static void testChangedSourceRefused(Path base) throws Exception {
        Files.createDirectories(base);
        Path source = base.resolve("source");
        Files.createDirectory(source);
        Path file = source.resolve("photo.png");
        writeImage(file, Color.CYAN);
        ImageCatalog.ScanResult scan = ImageCatalog.scan(source, null);
        ImageCatalog.ImageRecord item = scan.images().get(0);
        item.decision = ImageCatalog.Side.LEFT;
        item.sha256 = ImageCatalog.decode(scan.root(), item, scan.identity()).sha256();
        writeImage(file, Color.YELLOW);
        expect(IOException.class,
                () -> SafeApply.prepare(scan.root(), scan.identity(), base.resolve("target"), null, List.of(item), 0),
                "source replacement is refused");
        check(Files.exists(file), "changed source remains available");
    }

    private static void testSymlinkRejected(Path base) throws Exception {
        Files.createDirectories(base);
        Path source = base.resolve("source");
        Path outside = base.resolve("outside");
        Files.createDirectory(source);
        Files.createDirectory(outside);
        writeImage(outside.resolve("photo.png"), Color.PINK);
        try { Files.createSymbolicLink(source.resolve("link"), outside); }
        catch (IOException | UnsupportedOperationException | SecurityException error) {
            System.out.println("Symlink test skipped by this platform's permissions.");
            return;
        }
        expect(IOException.class, () -> ImageCatalog.scan(source, null), "nested source symlink is rejected");
    }

    private static ImageCatalog.ImageRecord find(List<ImageCatalog.ImageRecord> images, String relative) {
        return images.stream().filter(image -> image.relativePath.toString().replace('\\', '/').equals(relative))
                .findFirst().orElseThrow();
    }

    private static void writeImage(Path path, Color color) throws IOException {
        Files.createDirectories(path.getParent());
        BufferedImage image = new BufferedImage(32, 24, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
        graphics.dispose();
        ImageIO.write(image, "png", path.toFile());
    }

    private static void expect(Class<? extends Throwable> expected, Throwing action, String name) throws Exception {
        try { action.run(); }
        catch (Throwable error) {
            if (expected.isInstance(error)) return;
            throw new AssertionError(name + " failed with " + error, error);
        }
        throw new AssertionError(name + " did not fail");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    @FunctionalInterface private interface Throwing { void run() throws Exception; }
}
