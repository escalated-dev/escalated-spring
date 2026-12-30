package dev.escalated.services.email.inbound;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * Reference {@link AttachmentStorage} for hosts without cloud
 * storage — writes to the local filesystem under a configured root.
 * Files are prefixed with a UTC timestamp (including nanos) and a random part to avoid
 * collisions between uploads with the same original filename.
 *
 * <p>Host apps with durable cloud storage needs should implement
 * {@link AttachmentStorage} themselves and inject their S3 / GCS /
 * Azure adapter into {@link AttachmentDownloader} instead of using
 * this class.
 */
public class LocalFileAttachmentStorage implements AttachmentStorage {

    private static final DateTimeFormatter PREFIX = DateTimeFormatter
            .ofPattern("yyyyMMddHHmmss")
            .withZone(ZoneOffset.UTC);

    /** The length of the {@code file_path} column. */
    private static final int MAX_PATH = 255;
    /** How much of the original filename a stored name keeps. */
    private static final int MAX_NAME = 100;
    /** The same in UTF-8 bytes. */
    private static final int MAX_NAME_BYTES = 180;

    private final Path root;

    public LocalFileAttachmentStorage(Path root) {
        if (root == null) {
            throw new IllegalArgumentException("Local file storage root is required.");
        }
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new RuntimeException("Cannot create storage root: " + root, e);
        }
        this.root = root;
    }

    public Path getRoot() {
        return root;
    }

    @Override
    public String put(String filename, byte[] content, String contentType) {
        Instant now = Instant.now();
        String prefix = PREFIX.format(now) + "-" + now.getNano()
                + "-" + UUID.randomUUID().toString().substring(0, 8);
        // The end of the name, so that the extension stays.
        int room = MAX_PATH - root.resolve(prefix + "-").toString().length();
        int start = Math.max(0, filename.length() - Math.max(0, Math.min(room, MAX_NAME)));
        // File systems limit a name in bytes, so names in other scripts keep fewer characters.
        while (filename.substring(start).getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
            start++;
        }
        if (start > 0 && start < filename.length() && Character.isLowSurrogate(filename.charAt(start))) {
            start++;
        }
        Path full = root.resolve(prefix + "-" + filename.substring(start));

        try {
            Files.write(full, content);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(full);
            } catch (IOException ignored) {
                // best-effort cleanup
            }
            throw new RuntimeException("Cannot write file: " + full, e);
        }
        return full.toString();
    }

    /** Only files under the root: a stored path may come from elsewhere in the host. */
    @Override
    public boolean delete(String path) {
        Path file;
        try {
            file = Path.of(path).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return false;
        }
        Path base = root.toAbsolutePath().normalize();
        if (file.equals(base) || !file.startsWith(base)) {
            return false;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot delete file: " + file, e);
        }
        return true;
    }
}
