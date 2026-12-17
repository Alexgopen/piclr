package piclr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Conservative, journaled same-file-store moves. */
public final class SafeApply {
    private SafeApply() {}

    public record DestinationLease(Path target, ImageCatalog.Identity root,
                                   ImageCatalog.Identity left, ImageCatalog.Identity right) {}
    public record Summary(int left, int right, int liked, int unclassified, long bytes) {}
    public record Progress(int completed, int total, String relativePath) {}
    public record Recovery(String id, String status, int moved, int total, Path target) {}
    public record Result(boolean success, int moved, int total, String journalId,
                         String error, DestinationLease lease, List<String> movedIds) {}

    public record Move(String id, Path relative, ImageCatalog.Identity identity, String sha256,
                       ImageCatalog.Side side, boolean liked) {}

    public static final class Plan {
        public final Path source;
        public final ImageCatalog.Identity sourceIdentity;
        public final Path target;
        public final DestinationLease lease;
        public final List<Move> moves;
        public final Summary summary;

        Plan(Path source, ImageCatalog.Identity sourceIdentity, Path target,
             DestinationLease lease, List<Move> moves, Summary summary) {
            this.source = source;
            this.sourceIdentity = sourceIdentity;
            this.target = target;
            this.lease = lease;
            this.moves = List.copyOf(moves);
            this.summary = summary;
        }
    }

    public static Path journalDirectory() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Path home = Path.of(System.getProperty("user.home", "."));
        if (os.contains("win")) {
            String local = System.getenv("LOCALAPPDATA");
            return (local == null ? home.resolve("AppData/Local") : Path.of(local))
                    .resolve("PICLR/state/journals");
        }
        if (os.contains("mac")) return home.resolve("Library/Application Support/PICLR/state/journals");
        String xdg = System.getenv("XDG_STATE_HOME");
        Path base = xdg == null || xdg.isBlank() ? home.resolve(".local/state") : Path.of(xdg);
        return base.resolve("piclr/journals");
    }

    public static Plan prepare(Path source, ImageCatalog.Identity sourceIdentity, Path requestedTarget,
                               DestinationLease lease, List<ImageCatalog.ImageRecord> selected,
                               int unclassified) throws IOException {
        if (source == null || sourceIdentity == null) throw new IOException("Choose a Source folder first.");
        Path root = source.toRealPath();
        BasicFileAttributes rootAttrs = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sourceIdentity.matchesDirectory(rootAttrs)) throw new IOException("The Source folder changed after selection.");
        if (!sourceIdentity.hasStableFileKey()) throw new IOException("This file system does not provide stable Source identity.");
        if (selected.isEmpty()) throw new IOException("Swipe at least one photo left or right before saving.");
        Path target = normalizeTarget(requestedTarget);
        if (target.equals(root)) throw new IOException("Target must be a different, new folder.");
        if (root.startsWith(target)) throw new IOException("Target cannot contain the Source folder.");
        if (!Files.isWritable(target.getParent())) throw new IOException("The Target location is not writable.");
        FileStore sourceStore = Files.getFileStore(root);
        FileStore targetStore = Files.getFileStore(target.getParent());
        if (!sourceStore.equals(targetStore)) {
            throw new IOException("Source and Target are on different file systems. PICLR refuses cross-device moves.");
        }

        if (lease == null) {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException("Choose a new Target folder; existing folders are never reused.");
            }
        } else {
            if (!lease.target.equals(target)) throw new IOException("This sorting session is locked to its original Target.");
            verifyLease(lease);
        }

        List<Move> moves = new ArrayList<>();
        Set<String> destinations = new HashSet<>();
        int left = 0, right = 0, liked = 0;
        long bytes = 0;
        for (ImageCatalog.ImageRecord image : selected) {
            if (image.decision == null) continue;
            ImageCatalog.validateRelative(image.relativePath);
            if (!image.identity.hasStableFileKey()) {
                throw new IOException("This file system does not provide stable image identities.");
            }
            if (image.sha256 == null) throw new IOException("Wait for every selected image to finish loading before saving.");
            String actualHash = ImageCatalog.hash(root, image.relativePath, image.identity, sourceIdentity);
            if (!actualHash.equals(image.sha256)) throw new IOException("An image changed after it was reviewed: " + image.relativePath);
            Path relativeDestination = destinationRelative(image.decision, image.liked, image.relativePath);
            String collisionKey = collisionKey(relativeDestination);
            if (!destinations.add(collisionKey)) throw new IOException("Two images map to the same Target path: " + relativeDestination);
            Path destination = target.resolve(relativeDestination).normalize();
            if (!destination.startsWith(target)) throw new IOException("A planned image path escapes the Target folder.");
            checkDestinationPath(target, relativeDestination, lease != null);
            Path sourceFile = root.resolve(image.relativePath).normalize();
            if (!sourceFile.startsWith(root) || !Files.isWritable(sourceFile.getParent())) {
                throw new IOException("A selected image cannot be safely moved: " + image.relativePath);
            }
            if (!Files.getFileStore(sourceFile).equals(targetStore)) {
                throw new IOException("A selected image is on a different file system from Target: " + image.relativePath);
            }
            moves.add(new Move(image.id, image.relativePath, image.identity, image.sha256, image.decision, image.liked));
            if (image.decision == ImageCatalog.Side.LEFT) left++; else right++;
            if (image.liked) liked++;
            bytes = Math.addExact(bytes, image.size);
        }
        return new Plan(root, sourceIdentity, target, lease, moves,
                new Summary(left, right, liked, unclassified, bytes));
    }

    private static String collisionKey(Path relative) {
        String value = relative.toString();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win") || os.contains("mac")) {
            value = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD).toLowerCase(Locale.ROOT);
        }
        return value;
    }

    private static Path destinationRelative(ImageCatalog.Side side, boolean liked, Path sourceRelative) {
        Path result = Path.of(side == ImageCatalog.Side.LEFT ? "left" : "right");
        if (liked) result = result.resolve("liked");
        return result.resolve(sourceRelative).normalize();
    }

    private static Path normalizeTarget(Path requested) throws IOException {
        if (requested == null || requested.getFileName() == null) throw new IOException("Choose a Target folder name.");
        Path absolute = requested.toAbsolutePath().normalize();
        ImageCatalog.validatePathRoundTrip(absolute);
        Path parent = absolute.getParent();
        if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The Target's parent folder must already exist.");
        }
        rejectSymlinkComponents(parent);
        return parent.toRealPath(LinkOption.NOFOLLOW_LINKS).resolve(absolute.getFileName()).normalize();
    }

    private static void rejectSymlinkComponents(Path directory) throws IOException {
        Path cursor = directory.getRoot();
        if (cursor == null) throw new IOException("The Target path must be absolute.");
        for (Path part : directory) {
            cursor = cursor.resolve(part);
            BasicFileAttributes attributes = Files.readAttributes(cursor, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
                throw new IOException("The Target path contains a symbolic link or non-folder component.");
            }
        }
    }

    private static void checkDestinationPath(Path target, Path relative, boolean targetOwned) throws IOException {
        Path current = target;
        int component = 0;
        int total = relative.getNameCount();
        for (Path part : relative) {
            current = current.resolve(part);
            component++;
            boolean last = component == total;
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attributes = Files.readAttributes(current, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink()) throw new IOException("The Target contains a symbolic link.");
                if (last) throw new FileAlreadyExistsException("A file already exists at " + current);
                if (!attributes.isDirectory()) throw new IOException("A Target path component is not a folder.");
            } else if (!targetOwned && !last && component == 1) {
                // The initial left/right buckets will be created exclusively during Apply.
            }
        }
    }

    private static void verifyLease(DestinationLease lease) throws IOException {
        verifyDirectory(lease.target, lease.root, "Target");
        verifyDirectory(lease.target.resolve("left"), lease.left, "Left bucket");
        verifyDirectory(lease.target.resolve("right"), lease.right, "Right bucket");
    }

    private static ImageCatalog.Identity directoryIdentity(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink()) throw new IOException("Expected a real folder: " + path);
        ImageCatalog.Identity identity = new ImageCatalog.Identity(attributes);
        if (!identity.hasStableFileKey()) throw new IOException("This file system does not provide stable folder identities.");
        return identity;
    }

    private static void verifyDirectory(Path path, ImageCatalog.Identity expected, String label) throws IOException {
        if (expected == null || !expected.matchesDirectory(Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS))) throw new IOException(label + " changed since PICLR created it.");
    }

    private static void verifyLinkedFile(Path sourceRoot, Path relative, Path source, Path destination,
                                         ImageCatalog.Identity expected, ImageCatalog.Identity rootIdentity,
                                         String expectedHash) throws IOException {
        if (!ImageCatalog.hashStandalone(destination).equals(expectedHash)) {
            throw new IOException("The linked destination failed its content check.");
        }
        ImageCatalog.verify(sourceRoot, relative, expected, rootIdentity);
        BasicFileAttributes sourceAttributes = Files.readAttributes(source, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        BasicFileAttributes destinationAttributes = Files.readAttributes(destination, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!expected.matches(sourceAttributes) || !expected.matches(destinationAttributes)
                || !String.valueOf(sourceAttributes.fileKey()).equals(String.valueOf(destinationAttributes.fileKey()))) {
            throw new IOException("The source or linked destination changed before relocation.");
        }
    }

    public static Result apply(Plan plan, Path journalDirectory, Consumer<Progress> progress) {
        Properties journal = new Properties();
        String id = UUID.randomUUID().toString();
        Path journalPath = journalDirectory.resolve(id + ".properties");
        DestinationLease lease = plan.lease;
        List<String> movedIds = new ArrayList<>();
        int completed = 0;
        journal.setProperty("version", "1");
        journal.setProperty("id", id);
        journal.setProperty("source", plan.source.toString());
        journal.setProperty("source.identity", encodeIdentity(plan.sourceIdentity));
        journal.setProperty("target", plan.target.toString());
        journal.setProperty("target.identity", "");
        journal.setProperty("left.identity", "");
        journal.setProperty("right.identity", "");
        journal.setProperty("status", "preparing");
        journal.setProperty("move.count", Integer.toString(plan.moves.size()));
        for (int i = 0; i < plan.moves.size(); i++) writeMove(journal, i, plan.moves.get(i), "pending");
        try {
            Files.createDirectories(journalDirectory);
            writeJournal(journalPath, journal); // durable before target or image mutation
            if (lease == null) {
                Files.createDirectory(plan.target); // exclusive; refuses concurrent creation
                ImageCatalog.Identity root = directoryIdentity(plan.target);
                Files.createDirectory(plan.target.resolve("left"));
                ImageCatalog.Identity left = directoryIdentity(plan.target.resolve("left"));
                Files.createDirectory(plan.target.resolve("right"));
                ImageCatalog.Identity right = directoryIdentity(plan.target.resolve("right"));
                lease = new DestinationLease(plan.target, root, left, right);
            } else {
                verifyLease(lease);
            }
            writeLease(journal, lease);
            journal.setProperty("status", "running");
            writeJournal(journalPath, journal);

            for (int i = 0; i < plan.moves.size(); i++) {
                Move move = plan.moves.get(i);
                Path source = plan.source.resolve(move.relative).normalize();
                Path relativeDestination = destinationRelative(move.side, move.liked, move.relative);
                Path destination = plan.target.resolve(relativeDestination).normalize();
                ensureOwnedParents(plan.target, relativeDestination.getParent());
                ImageCatalog.verify(plan.source, move.relative, move.identity, plan.sourceIdentity);
                Files.createLink(destination, source); // exclusive destination creation; never replaces a file
                journal.setProperty("move." + i + ".status", "linked-pending-source-removal");
                writeJournal(journalPath, journal);
                verifyLinkedFile(plan.source, move.relative, source, destination, move.identity,
                        plan.sourceIdentity, move.sha256);
                Files.delete(source);
                journal.setProperty("move." + i + ".status", "moved-pending-checkpoint");
                writeJournal(journalPath, journal);
                journal.setProperty("move." + i + ".status", "completed");
                writeJournal(journalPath, journal);
                movedIds.add(move.id);
                completed++;
                if (progress != null) progress.accept(new Progress(completed, plan.moves.size(), move.relative.toString()));
            }
            journal.setProperty("status", "completed");
            writeJournal(journalPath, journal);
            return new Result(true, completed, plan.moves.size(), id, null, lease, List.copyOf(movedIds));
        } catch (Exception error) {
            reconcileAfterFailure(plan, journal, movedIds);
            journal.setProperty("status", "partial");
            try { writeJournal(journalPath, journal); } catch (IOException ignored) { }
            int actuallyCompleted = countCompleted(journal);
            return new Result(false, actuallyCompleted, plan.moves.size(), id,
                    error.getMessage() == null ? error.toString() : error.getMessage(), lease,
                    List.copyOf(movedIds));
        }
    }

    private static void reconcileAfterFailure(Plan plan, Properties journal, List<String> movedIds) {
        for (int i = 0; i < plan.moves.size(); i++) {
            String key = "move." + i + ".";
            if ("completed".equals(journal.getProperty(key + "status"))) continue;
            Move move = plan.moves.get(i);
            Path source = plan.source.resolve(move.relative).normalize();
            Path destination = plan.target.resolve(destinationRelative(move.side, move.liked, move.relative)).normalize();
            try {
                boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
                boolean destinationExists = Files.exists(destination, LinkOption.NOFOLLOW_LINKS);
                if (!sourceExists && destinationExists) {
                    BasicFileAttributes attributes = Files.readAttributes(destination, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (move.identity.matches(attributes) && ImageCatalog.hashStandalone(destination).equals(move.sha256)) {
                        journal.setProperty(key + "status", "completed");
                        movedIds.add(move.id);
                    }
                }
            } catch (Exception ignored) { }
        }
    }

    private static void ensureOwnedParents(Path target, Path relativeParent) throws IOException {
        if (relativeParent == null) return;
        Path current = target;
        int index = 0;
        int count = relativeParent.getNameCount();
        for (Path part : relativeParent) {
            current = current.resolve(part);
            index++;
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) throw new IOException("A destination folder was replaced or is unsafe.");
            } else {
                Files.createDirectory(current);
                forceDirectory(current.getParent());
            }
            if (index < count && !current.normalize().startsWith(target)) throw new IOException("Destination path escaped the Target.");
        }
    }

    private static void writeMove(Properties properties, int index, Move move, String status) {
        String key = "move." + index + ".";
        properties.setProperty(key + "id", move.id);
        properties.setProperty(key + "relative", move.relative.toString());
        properties.setProperty(key + "identity", encodeIdentity(move.identity));
        properties.setProperty(key + "sha256", move.sha256);
        properties.setProperty(key + "side", move.side.name());
        properties.setProperty(key + "liked", Boolean.toString(move.liked));
        properties.setProperty(key + "status", status);
    }

    private static void writeLease(Properties properties, DestinationLease lease) {
        properties.setProperty("target.identity", encodeIdentity(lease.root));
        properties.setProperty("left.identity", encodeIdentity(lease.left));
        properties.setProperty("right.identity", encodeIdentity(lease.right));
    }

    private static String encodeIdentity(ImageCatalog.Identity identity) {
        if (identity == null) return "";
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                (identity.fileKey + "\n" + identity.size + "\n" + identity.modified + "\n"
                        + identity.created).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static ImageCatalog.Identity decodeIdentity(String value) throws IOException {
        if (value == null || value.isEmpty()) return null;
        String decoded = new String(java.util.Base64.getUrlDecoder().decode(value), java.nio.charset.StandardCharsets.UTF_8);
        String[] fields = decoded.split("\\n", -1);
        if (fields.length != 4) throw new IOException("Invalid operation journal identity.");
        try {
            return new StoredIdentity(fields[0], Long.parseLong(fields[1]),
                    java.nio.file.attribute.FileTime.from(java.time.Instant.parse(fields[2])),
                    java.nio.file.attribute.FileTime.from(java.time.Instant.parse(fields[3]))).toIdentity();
        } catch (RuntimeException error) {
            throw new IOException("Invalid operation journal identity.", error);
        }
    }

    /* Converts stable journal fields back into the public identity representation. */
    private record StoredIdentity(String fileKey, long size, java.nio.file.attribute.FileTime modified,
                                  java.nio.file.attribute.FileTime created) {
        ImageCatalog.Identity toIdentity() {
            return new ImageCatalog.Identity(new BasicFileAttributes() {
                @Override public java.nio.file.attribute.FileTime lastModifiedTime() { return modified; }
                @Override public java.nio.file.attribute.FileTime lastAccessTime() { return modified; }
                @Override public java.nio.file.attribute.FileTime creationTime() { return created; }
                @Override public boolean isRegularFile() { return false; }
                @Override public boolean isDirectory() { return false; }
                @Override public boolean isSymbolicLink() { return false; }
                @Override public boolean isOther() { return false; }
                @Override public long size() { return size; }
                @Override public Object fileKey() { return fileKey; }
            });
        }
    }

    private static void writeJournal(Path journal, Properties properties) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        properties.store(bytes, "PICLR operation journal");
        Path temp = Files.createTempFile(journal.getParent(), ".piclr-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes.toByteArray());
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            try {
                Files.move(temp, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException error) {
                Files.move(temp, journal, StandardCopyOption.REPLACE_EXISTING);
            }
            forceDirectory(journal.getParent());
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void forceDirectory(Path directory) {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
        catch (Exception ignored) { }
    }

    private static int countCompleted(Properties journal) {
        int count = parseInt(journal.getProperty("move.count"), 0);
        int completed = 0;
        for (int i = 0; i < count; i++) if ("completed".equals(journal.getProperty("move." + i + ".status"))) completed++;
        return completed;
    }

    private static int parseInt(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (Exception ignored) { return fallback; }
    }

    public static List<Recovery> recoveries(Path directory) {
        if (!Files.isDirectory(directory)) return List.of();
        List<Recovery> result = new ArrayList<>();
        try (var files = Files.list(directory)) {
            for (Path path : files.filter(file -> file.getFileName().toString().endsWith(".properties")).toList()) {
                Properties properties = readJournal(path);
                String status = properties.getProperty("status", "unknown");
                if (status.equals("completed")) continue;
                result.add(new Recovery(properties.getProperty("id", ""), status,
                        countCompleted(properties), parseInt(properties.getProperty("move.count"), 0),
                        Path.of(properties.getProperty("target", ""))));
            }
        } catch (Exception ignored) { }
        return List.copyOf(result);
    }

    public static Result resume(Path directory, String id, Consumer<Progress> progress) {
        Path path = directory.resolve(id + ".properties");
        Properties journal = null;
        try {
            journal = readJournal(path);
            if (!id.equals(journal.getProperty("id"))) throw new IOException("Recovery journal ID does not match.");
            Path source = Path.of(journal.getProperty("source")).toRealPath();
            ImageCatalog.Identity sourceIdentity = decodeIdentity(journal.getProperty("source.identity"));
            Path target = Path.of(journal.getProperty("target")).toAbsolutePath().normalize();
            ImageCatalog.Identity targetIdentity = decodeIdentity(journal.getProperty("target.identity"));
            ImageCatalog.Identity leftIdentity = decodeIdentity(journal.getProperty("left.identity"));
            ImageCatalog.Identity rightIdentity = decodeIdentity(journal.getProperty("right.identity"));
            if (targetIdentity == null || leftIdentity == null || rightIdentity == null) {
                throw new IOException("The target was interrupted while being created. Review it manually; PICLR will not reuse it.");
            }
            DestinationLease lease = new DestinationLease(target, targetIdentity, leftIdentity, rightIdentity);
            verifyLease(lease);
            if (!sourceIdentity.matchesDirectory(Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("The original Source folder changed; recovery was refused.");
            }
            int count = parseInt(journal.getProperty("move.count"), 0);
            int completed = countCompleted(journal);
            List<String> movedIds = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String key = "move." + i + ".";
                if ("completed".equals(journal.getProperty(key + "status"))) continue;
                Move move = readMove(journal, i);
                Path src = source.resolve(move.relative).normalize();
                Path relativeDestination = destinationRelative(move.side, move.liked, move.relative);
                Path dst = target.resolve(relativeDestination).normalize();
                boolean srcExists = Files.exists(src, LinkOption.NOFOLLOW_LINKS);
                boolean dstExists = Files.exists(dst, LinkOption.NOFOLLOW_LINKS);
                if (dstExists && !srcExists) {
                    BasicFileAttributes destinationAttributes = Files.readAttributes(dst, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!move.identity.matches(destinationAttributes) || !ImageCatalog.hashStandalone(dst).equals(move.sha256)) {
                        throw new IOException("A destination file changed; recovery stopped: " + move.relative);
                    }
                    journal.setProperty(key + "status", "completed");
                    writeJournal(path, journal);
                    completed++;
                    movedIds.add(move.id);
                    if (progress != null) progress.accept(new Progress(completed, count, move.relative.toString()));
                    continue;
                }
                if (srcExists && dstExists) {
                    verifyLinkedFile(source, move.relative, src, dst, move.identity, sourceIdentity, move.sha256);
                    Files.delete(src);
                    journal.setProperty(key + "status", "moved-pending-checkpoint");
                    writeJournal(path, journal);
                    journal.setProperty(key + "status", "completed");
                    writeJournal(path, journal);
                    completed++;
                    movedIds.add(move.id);
                    if (progress != null) progress.accept(new Progress(completed, count, move.relative.toString()));
                    continue;
                }
                if (!srcExists) throw new IOException("Both source and destination are missing for " + move.relative);
                ensureOwnedParents(target, relativeDestination.getParent());
                String sourceHash = ImageCatalog.hash(source, move.relative, move.identity, sourceIdentity);
                if (!sourceHash.equals(move.sha256)) throw new IOException("Source changed; recovery stopped: " + move.relative);
                Files.createLink(dst, src);
                journal.setProperty(key + "status", "linked-pending-source-removal");
                writeJournal(path, journal);
                verifyLinkedFile(source, move.relative, src, dst, move.identity, sourceIdentity, move.sha256);
                Files.delete(src);
                journal.setProperty(key + "status", "moved-pending-checkpoint");
                writeJournal(path, journal);
                journal.setProperty(key + "status", "completed");
                writeJournal(path, journal);
                completed++;
                movedIds.add(move.id);
                if (progress != null) progress.accept(new Progress(completed, count, move.relative.toString()));
            }
            journal.setProperty("status", "completed");
            writeJournal(path, journal);
            return new Result(true, completed, count, id, null, lease, List.copyOf(movedIds));
        } catch (Exception error) {
            return new Result(false, journal == null ? 0 : countCompleted(journal),
                    journal == null ? 0 : parseInt(journal.getProperty("move.count"), 0), id,
                    error.getMessage() == null ? error.toString() : error.getMessage(), null, List.of());
        }
    }

    private static Move readMove(Properties properties, int index) throws IOException {
        String key = "move." + index + ".";
        try {
            Path relative = Path.of(properties.getProperty(key + "relative"));
            ImageCatalog.validateRelative(relative);
            return new Move(properties.getProperty(key + "id"), relative,
                    decodeIdentity(properties.getProperty(key + "identity")), properties.getProperty(key + "sha256"),
                    ImageCatalog.Side.valueOf(properties.getProperty(key + "side")),
                    Boolean.parseBoolean(properties.getProperty(key + "liked")));
        } catch (RuntimeException error) {
            throw new IOException("The operation journal contains an invalid move.", error);
        }
    }

    private static Properties readJournal(Path path) throws IOException {
        Properties properties = new Properties();
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { properties.load(input); }
        return properties;
    }
}
