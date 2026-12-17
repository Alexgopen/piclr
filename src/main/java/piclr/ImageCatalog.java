package piclr;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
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
    public static final int PREVIEW_MAX_WIDTH = 576;
    public static final int PREVIEW_MAX_HEIGHT = 466;
    public static final int THUMBNAIL_WIDTH = 76;
    public static final int THUMBNAIL_HEIGHT = 52;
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

    public record Decoded(BufferedImage image, BufferedImage preview, String sha256,
                          long decodedBytes, int orientation) {}
    public record Previews(BufferedImage display, BufferedImage thumbnail, String sha256,
                           int orientation, int width, int height) {}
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
                reader.setInput(stream, true, false);
                int orientation = readOrientation(reader, data.bytes);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                long bytes = Math.multiplyExact(Math.multiplyExact((long) width, (long) height), 4L);
                if (width <= 0 || height <= 0 || bytes > MAX_DECODED_BYTES) {
                    throw new IOException("The decoded image would exceed the 96 MiB display limit.");
                }
                BufferedImage image = reader.read(0);
                if (image == null) throw new IOException("The image could not be decoded.");
                BufferedImage preview = createDisplayPreview(image, orientation,
                        PREVIEW_MAX_WIDTH, PREVIEW_MAX_HEIGHT);
                long imageBytes = (long) image.getWidth() * image.getHeight() * 4L;
                long previewBytes = (long) preview.getWidth() * preview.getHeight() * 4L;
                return new Decoded(image, preview, data.sha256, imageBytes + previewBytes, orientation);
            } catch (ArithmeticException exception) {
                throw new IOException("The image dimensions are too large.", exception);
            } finally {
                reader.dispose();
            }
        }
    }

    /** Builds display and filmstrip previews from decoder-subsampled pixels. */
    public static Previews decodePreviews(Path root, ImageRecord record,
                                          Identity rootIdentity) throws IOException {
        ReadData data = read(root, record.relativePath, record.identity, rootIdentity, record.sha256);
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(data.bytes))) {
            if (stream == null) throw new IOException("This image format is not supported by the bundled Java runtime.");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("This image format is not supported by the bundled Java runtime.");
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, false);
                int orientation = readOrientation(reader, data.bytes);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0) throw new IOException("The image dimensions are invalid.");
                int sample = sampleFactor(width, height, PREVIEW_MAX_WIDTH * 2, PREVIEW_MAX_HEIGHT * 2);
                javax.imageio.ImageReadParam parameters = reader.getDefaultReadParam();
                parameters.setSourceSubsampling(sample, sample, 0, 0);
                BufferedImage sampled = reader.read(0, parameters);
                if (sampled == null) throw new IOException("The image preview could not be decoded.");
                BufferedImage display = createDisplayPreview(sampled, orientation,
                        PREVIEW_MAX_WIDTH, PREVIEW_MAX_HEIGHT);
                BufferedImage thumbnail = renderThumbnail(sampled, orientation);
                return new Previews(display, thumbnail, data.sha256, orientation, width, height);
            } catch (IllegalArgumentException | ArithmeticException error) {
                throw new IOException("The image dimensions are invalid.", error);
            } finally {
                reader.dispose();
            }
        }
    }

    private static int sampleFactor(int width, int height, int maxWidth, int maxHeight) {
        return Math.max(1, (int) Math.ceil(Math.max(width / (double) maxWidth,
                height / (double) maxHeight)));
    }

    private static int readOrientation(ImageReader reader, byte[] encoded) {
        int orientation = 1;
        try { orientation = exifOrientation(reader.getImageMetadata(0)); }
        catch (IOException | RuntimeException ignored) { }
        return orientation == 1 ? jpegExifOrientation(encoded) : orientation;
    }

    private static int exifOrientation(IIOMetadata metadata) {
        if (metadata == null) return 1;
        String[] formats = metadata.getMetadataFormatNames();
        if (formats == null) return 1;
        for (String format : formats) {
            try {
                int orientation = findExifOrientation(metadata.getAsTree(format));
                if (orientation >= 1 && orientation <= 8) return orientation;
            } catch (IllegalArgumentException ignored) { }
        }
        return 1;
    }

    /** Reads only JPEG marker boundaries to find APP1 EXIF metadata; image decoding stays with ImageIO. */
    private static int jpegExifOrientation(byte[] jpeg) {
        if (jpeg.length < 4 || (jpeg[0] & 0xff) != 0xff || (jpeg[1] & 0xff) != 0xd8) return 1;
        int offset = 2;
        while (offset + 1 < jpeg.length && (jpeg[offset] & 0xff) == 0xff) {
            while (offset < jpeg.length && (jpeg[offset] & 0xff) == 0xff) offset++;
            if (offset >= jpeg.length) return 1;
            int marker = jpeg[offset++] & 0xff;
            if (marker == 0xd9 || marker == 0xda) return 1;
            if (marker == 0x01 || (marker >= 0xd0 && marker <= 0xd7)) continue;
            if (offset + 2 > jpeg.length) return 1;
            int segmentLength = ((jpeg[offset] & 0xff) << 8) | (jpeg[offset + 1] & 0xff);
            if (segmentLength < 2 || offset + segmentLength > jpeg.length) return 1;
            if (marker == 0xe1) {
                byte[] payload = java.util.Arrays.copyOfRange(jpeg, offset + 2,
                        offset + segmentLength);
                int orientation = parseExifOrientation(payload);
                if (orientation != 1) return orientation;
            }
            offset += segmentLength;
        }
        return 1;
    }

    private static int findExifOrientation(Node node) {
        if (node instanceof IIOMetadataNode metadataNode && "unknown".equals(node.getNodeName())) {
            NamedNodeMap attributes = node.getAttributes();
            Node marker = attributes == null ? null : attributes.getNamedItem("MarkerTag");
            if (marker != null && "225".equals(marker.getNodeValue())
                    && metadataNode.getUserObject() instanceof byte[] payload) {
                int orientation = parseExifOrientation(payload);
                if (orientation != 1) return orientation;
            }
        }
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            int orientation = findExifOrientation(child);
            if (orientation != 1) return orientation;
        }
        return 1;
    }

    private static int parseExifOrientation(byte[] payload) {
        int start = payload.length >= 6 && payload[0] == 'E' && payload[1] == 'x'
                && payload[2] == 'i' && payload[3] == 'f' && payload[4] == 0 && payload[5] == 0 ? 6 : 0;
        if (payload.length - start < 8) return 1;
        boolean littleEndian;
        if (payload[start] == 'I' && payload[start + 1] == 'I') littleEndian = true;
        else if (payload[start] == 'M' && payload[start + 1] == 'M') littleEndian = false;
        else return 1;
        if (readU16(payload, start + 2, littleEndian) != 42) return 1;
        long offset = readU32(payload, start + 4, littleEndian);
        long directoryLong = start + offset;
        if (directoryLong < start || directoryLong + 2 > payload.length) return 1;
        int directory = (int) directoryLong;
        int entries = readU16(payload, directory, littleEndian);
        int limit = Math.min(entries, (payload.length - directory - 2) / 12);
        for (int index = 0; index < limit; index++) {
            int entry = directory + 2 + index * 12;
            if (readU16(payload, entry, littleEndian) != 0x0112
                    || readU16(payload, entry + 2, littleEndian) != 3) continue;
            long count = readU32(payload, entry + 4, littleEndian);
            if (count < 1) continue;
            long valuePosition = count == 1 ? entry + 8L : start + readU32(payload, entry + 8, littleEndian);
            if (valuePosition < start || valuePosition + 2 > payload.length) return 1;
            int value = readU16(payload, (int) valuePosition, littleEndian);
            return value >= 1 && value <= 8 ? value : 1;
        }
        return 1;
    }

    private static int readU16(byte[] bytes, int offset, boolean littleEndian) {
        if (offset < 0 || offset + 2 > bytes.length) return 0;
        int first = bytes[offset] & 0xff;
        int second = bytes[offset + 1] & 0xff;
        return littleEndian ? first | second << 8 : first << 8 | second;
    }

    private static long readU32(byte[] bytes, int offset, boolean littleEndian) {
        if (offset < 0 || offset + 4 > bytes.length) return Long.MAX_VALUE;
        long first = bytes[offset] & 0xffL;
        long second = bytes[offset + 1] & 0xffL;
        long third = bytes[offset + 2] & 0xffL;
        long fourth = bytes[offset + 3] & 0xffL;
        return littleEndian ? first | second << 8 | third << 16 | fourth << 24
                : first << 24 | second << 16 | third << 8 | fourth;
    }

    public static int displayWidth(BufferedImage image, int orientation) {
        return displayWidth(image.getWidth(), image.getHeight(), orientation);
    }

    public static int displayHeight(BufferedImage image, int orientation) {
        return displayHeight(image.getWidth(), image.getHeight(), orientation);
    }

    public static int displayWidth(int width, int height, int orientation) {
        return orientation >= 5 && orientation <= 8 ? height : width;
    }

    public static int displayHeight(int width, int height, int orientation) {
        return orientation >= 5 && orientation <= 8 ? width : height;
    }

    /** Renders a display-sized, orientation-correct preview away from the Swing event thread. */
    private static BufferedImage createDisplayPreview(BufferedImage image, int orientation,
                                                       int maxWidth, int maxHeight) {
        int displayWidth = displayWidth(image, orientation);
        int displayHeight = displayHeight(image, orientation);
        double fit = Math.min(maxWidth / (double) displayWidth, maxHeight / (double) displayHeight);
        int width = Math.max(1, (int) Math.round(displayWidth * fit));
        int height = Math.max(1, (int) Math.round(displayHeight * fit));
        BufferedImage current = image;
        int currentOrientation = orientation;
        int currentWidth = displayWidth;
        int currentHeight = displayHeight;
        while (currentWidth > width * 2 || currentHeight > height * 2) {
            int nextWidth = Math.max(width, (currentWidth + 1) / 2);
            int nextHeight = Math.max(height, (currentHeight + 1) / 2);
            current = scaleOriented(current, currentOrientation, nextWidth, nextHeight);
            currentOrientation = 1;
            currentWidth = nextWidth;
            currentHeight = nextHeight;
        }
        if (currentWidth != width || currentHeight != height || current == image) {
            current = scaleOriented(current, currentOrientation, width, height);
        }
        return current;
    }

    private static BufferedImage scaleOriented(BufferedImage image, int orientation, int width, int height) {
        BufferedImage scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = scaled.createGraphics();
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING,
                java.awt.RenderingHints.VALUE_RENDER_QUALITY);
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_ALPHA_INTERPOLATION,
                java.awt.RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY);
        drawOriented(graphics, image, orientation, 0, 0, width, height);
        graphics.dispose();
        return scaled;
    }

    private static BufferedImage renderThumbnail(BufferedImage image, int orientation) {
        int displayWidth = displayWidth(image, orientation);
        int displayHeight = displayHeight(image, orientation);
        double fit = Math.min(THUMBNAIL_WIDTH / (double) displayWidth,
                THUMBNAIL_HEIGHT / (double) displayHeight);
        int width = Math.max(1, (int) Math.round(displayWidth * fit));
        int height = Math.max(1, (int) Math.round(displayHeight * fit));
        BufferedImage thumbnail = new BufferedImage(THUMBNAIL_WIDTH, THUMBNAIL_HEIGHT,
                BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = thumbnail.createGraphics();
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        graphics.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING,
                java.awt.RenderingHints.VALUE_RENDER_QUALITY);
        drawOriented(graphics, image, orientation, (THUMBNAIL_WIDTH - width) / 2,
                (THUMBNAIL_HEIGHT - height) / 2, width, height);
        graphics.dispose();
        return thumbnail;
    }

    public static BufferedImage thumbnailFromPreview(BufferedImage preview) {
        return renderThumbnail(preview, 1);
    }

    /** Draws an image in its EXIF display orientation without changing its pixels or source file. */
    public static void drawOriented(Graphics2D graphics, BufferedImage image, int orientation,
                                    int x, int y, int width, int height) {
        int sourceWidth = image.getWidth();
        int sourceHeight = image.getHeight();
        int displayWidth = displayWidth(image, orientation);
        int displayHeight = displayHeight(image, orientation);
        AffineTransform transform = new AffineTransform();
        transform.translate(x, y);
        transform.scale(width / (double) displayWidth, height / (double) displayHeight);
        transform.concatenate(orientationTransform(orientation, sourceWidth, sourceHeight));
        graphics.drawImage(image, transform, null);
    }

    private static AffineTransform orientationTransform(int orientation, int width, int height) {
        return switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, width, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, width, height);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, height);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, height, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, height, width);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, width);
            default -> new AffineTransform();
        };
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
