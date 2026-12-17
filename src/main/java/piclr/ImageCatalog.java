package piclr;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Local image discovery and bounded image decoding. */
public final class ImageCatalog {
    public static final long MAX_COMPRESSED_BYTES = 32L * 1024 * 1024;
    public static final long MAX_DECODED_BYTES = 96L * 1024 * 1024;
    public static final long MAX_CACHE_BYTES = 256L * 1024 * 1024;
    private static final long MAX_PIXELS = MAX_DECODED_BYTES / 4;
    private static final Set<String> FORMATS = Set.of("jpg", "jpeg", "png", "gif", "bmp");

    private ImageCatalog() {}

    public enum Side { LEFT, RIGHT }

    public static final class Identity {
        public final String fileKey;
        public final long size;
        public final FileTime modified;
        public final FileTime created;

        public Identity(BasicFileAttributes attributes) {
            this.fileKey = String.valueOf(attributes.fileKey());
            this.size = attributes.size();
            this.modified = attributes.lastModifiedTime();
            this.created = attributes.creationTime();
        }

        public boolean matches(BasicFileAttributes attributes) {
            return attributes.isRegularFile() && matchesFields(attributes);
        }

        public boolean matchesDirectory(BasicFileAttributes attributes) {
            return attributes.isDirectory() && !attributes.isSymbolicLink()
                    && created.equals(attributes.creationTime())
                    && fileKey.equals(String.valueOf(attributes.fileKey()));
        }

        private boolean matchesFields(BasicFileAttributes attributes) {
            return !attributes.isSymbolicLink()
                    && size == attributes.size()
                    && modified.equals(attributes.lastModifiedTime())
                    && created.equals(attributes.creationTime())
                    && fileKey.equals(String.valueOf(attributes.fileKey()));
        }

        public boolean hasStableFileKey() {
            return !"null".equals(fileKey);
        }
    }

    public static final class ImageRecord {
        public final String id = UUID.randomUUID().toString();
        public final Path relativePath;
        public final Identity identity;
        public final long size;
        public volatile String sha256;
        public volatile Side decision;
        public volatile boolean liked;
        public volatile String loadError;

        ImageRecord(Path relativePath, Identity identity) {
            this.relativePath = relativePath;
            this.identity = identity;
            this.size = identity.size;
        }
    }

    public record Decoded(BufferedImage image, String sha256, long decodedBytes) {}
    public record ScanResult(Path root, Identity identity, List<ImageRecord> images) {}

    public static ScanResult scan(Path selectedRoot, Path excludedTarget) throws IOException {
        Path absolute = selectedRoot.toAbsolutePath().normalize();
        BasicFileAttributes rootAttrs = Files.readAttributes(absolute, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (rootAttrs.isSymbolicLink() || !rootAttrs.isDirectory()) {
            throw new IOException("Choose a real folder, not a symbolic link.");
        }
        Path root = absolute.toRealPath();
        validatePathRoundTrip(root);
        Identity rootIdentity = new Identity(Files.readAttributes(root, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS));
        Path exclusion = excludedTarget == null ? null : excludedTarget.toAbsolutePath().normalize();
        List<ImageRecord> images = new ArrayList<>();

        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                    throws IOException {
                if (attributes.isSymbolicLink()) {
                    throw new IOException("The source folder contains a symbolic link: " + directory);
                }
                if (exclusion != null && directory.toAbsolutePath().normalize().equals(exclusion)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink()) {
                    throw new IOException("The source folder contains a symbolic link: " + file);
                }
                if (!attributes.isRegularFile()) {
                    throw new IOException("The source folder contains a non-regular item: " + file);
                }
                if (!supported(file)) return FileVisitResult.CONTINUE;
                Path relative = root.relativize(file).normalize();
                validateRelative(relative);
                images.add(new ImageRecord(relative, new Identity(attributes)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                throw new IOException("Could not scan " + file + ": " + error.getMessage(), error);
            }
        });

        images.sort(Comparator.comparing((ImageRecord item) -> item.relativePath.toString().toLowerCase(Locale.ROOT))
                .thenComparing(item -> item.relativePath.toString()));
        return new ScanResult(root, rootIdentity, List.copyOf(images));
    }

    public static boolean supported(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot >= 0 && FORMATS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    public static void validateRelative(Path relative) throws IOException {
        if (relative == null || relative.isAbsolute() || relative.getNameCount() == 0) {
            throw new IOException("An image path is not safely relative.");
        }
        validatePathRoundTrip(relative);
        for (Path part : relative) {
            if (part.toString().equals("..") || part.toString().equals(".") || part.toString().isEmpty()) {
                throw new IOException("An image path contains an unsafe component.");
            }
        }
    }

    public static void validatePathRoundTrip(Path path) throws IOException {
        try {
            if (!Path.of(path.toString()).equals(path)) {
                throw new IOException("A path contains a filename Java cannot preserve safely on this system.");
            }
        } catch (java.nio.file.InvalidPathException error) {
            throw new IOException("A path cannot be represented safely on this system.", error);
        }
    }

    public static Decoded decode(Path root, ImageRecord record, Identity rootIdentity) throws IOException {
        ReadData data = read(root, record.relativePath, record.identity, rootIdentity, record.sha256);
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(data.bytes))) {
            if (stream == null) throw new IOException("This image format is not supported by the bundled Java runtime.");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("This image format is not supported by the bundled Java runtime.");
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                long bytes = Math.multiplyExact(Math.multiplyExact((long) width, (long) height), 4L);
                if (width <= 0 || height <= 0 || bytes > MAX_DECODED_BYTES) {
                    throw new IOException("The decoded image would exceed the 96 MiB display limit.");
                }
                BufferedImage image = reader.read(0);
                if (image == null) throw new IOException("The image could not be decoded.");
                return new Decoded(image, data.sha256, (long) image.getWidth() * image.getHeight() * 4L);
            } catch (ArithmeticException exception) {
                throw new IOException("The image dimensions are too large.", exception);
            } finally {
                reader.dispose();
            }
        }
    }

    public static String hash(Path root, Path relative, Identity expected, Identity rootIdentity) throws IOException {
        return read(root, relative, expected, rootIdentity, null).sha256;
    }

    public static void verify(Path root, Path relative, Identity expected, Identity rootIdentity) throws IOException {
        validateRelative(relative);
        Path canonicalRoot = root.toRealPath();
        BasicFileAttributes rootAttrs = Files.readAttributes(canonicalRoot, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (rootAttrs.isSymbolicLink() || !rootIdentity.matchesDirectory(rootAttrs)) {
            throw new IOException("The source folder changed after it was selected.");
        }
        Path current = canonicalRoot;
        int index = 0;
        for (Path part : relative) {
            current = current.resolve(part);
            index++;
            BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink()) throw new IOException("A source path now contains a symbolic link.");
            if (index < relative.getNameCount() && !attrs.isDirectory()) {
                throw new IOException("A source folder changed during review.");
            }
            if (index == relative.getNameCount() && !expected.matches(attrs)) {
                throw new IOException("This image changed after it was reviewed. Select the source folder again.");
            }
        }
    }

    public static String hashStandalone(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || !attrs.isRegularFile()) throw new IOException("Expected a regular file.");
        Identity identity = new Identity(attrs);
        String hash = digest(path, attrs.size()).sha256;
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!identity.matches(after)) throw new IOException("The file changed while it was being checked.");
        return hash;
    }

    private record ReadData(byte[] bytes, String sha256) {}

    private static ReadData read(Path root, Path relative, Identity expected, Identity rootIdentity,
                                 String expectedHash) throws IOException {
        validateRelative(relative);
        Path canonicalRoot = root.toRealPath();
        BasicFileAttributes rootAttrs = Files.readAttributes(canonicalRoot, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (rootAttrs.isSymbolicLink() || !rootIdentity.matchesDirectory(rootAttrs)) {
            throw new IOException("The source folder changed after it was selected.");
        }
        Path current = canonicalRoot;
        int index = 0;
        for (Path part : relative) {
            current = current.resolve(part);
            index++;
            BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink()) throw new IOException("A source path now contains a symbolic link.");
            if (index < relative.getNameCount() && !attrs.isDirectory()) {
                throw new IOException("A source folder changed during review.");
            }
            if (index == relative.getNameCount() && !expected.matches(attrs)) {
                throw new IOException("This image changed after it was reviewed. Select the source folder again.");
            }
        }
        if (expected.size > MAX_COMPRESSED_BYTES) throw new IOException("The image is larger than 32 MiB.");
        ReadData data = digest(current, expected.size);
        BasicFileAttributes after = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!expected.matches(after)) throw new IOException("This image changed while it was being read.");
        if (expectedHash != null && !expectedHash.equals(data.sha256)) {
            throw new IOException("This image's contents changed after it was reviewed.");
        }
        return data;
    }

    private static ReadData digest(Path path, long expectedSize) throws IOException {
        if (expectedSize < 0 || expectedSize > MAX_COMPRESSED_BYTES) {
            throw new IOException("The image is larger than 32 MiB.");
        }
        MessageDigest digest = sha256();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) expectedSize);
        Set<OpenOption> options = new HashSet<>();
        options.add(StandardOpenOption.READ);
        options.add(LinkOption.NOFOLLOW_LINKS);
        try (SeekableByteChannel channel = Files.newByteChannel(path, options);
             InputStream raw = Channels.newInputStream(channel);
             DigestInputStream input = new DigestInputStream(raw, digest)) {
            byte[] buffer = new byte[64 * 1024];
            long count = 0;
            for (int read; (read = input.read(buffer)) != -1;) {
                count += read;
                if (count > MAX_COMPRESSED_BYTES) throw new IOException("The image is larger than 32 MiB.");
                bytes.write(buffer, 0, read);
            }
            if (count != expectedSize) throw new IOException("The image changed while being read.");
        }
        return new ReadData(bytes.toByteArray(), HexFormat.of().formatHex(digest.digest()));
    }

    static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
