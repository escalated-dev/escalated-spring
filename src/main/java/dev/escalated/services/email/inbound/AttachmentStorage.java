package dev.escalated.services.email.inbound;

/**
 * Minimal contract for writing attachment bytes to a backend.
 * Implementations can persist to local filesystem
 * ({@link LocalFileAttachmentStorage}), S3, GCS, Azure Blob, etc.
 *
 * <p>{@link #put} returns a storage-specific path/key that can later
 * be used to retrieve the file and is persisted on
 * {@link dev.escalated.models.Attachment#getFilePath()}.
 */
public interface AttachmentStorage {

    /**
     * Persist the given content and return a storage-specific path
     * or key.
     */
    String put(String filename, byte[] content, String contentType);

    /**
     * Delete the file at a path {@link #put} returned, for the data
     * retention purge. Deleting a file that is already gone succeeds.
     *
     * <p>The purge itself counts the attachments that use a path and calls
     * this once, when the last of them is gone. A storage whose {@link #put}
     * returns the same path for the same content must therefore not keep its
     * own count per upload: the file would never be deleted.
     *
     * @return true when the file is gone; false when this storage does not
     *     delete files (the default) or the path is not one of its own.
     *     Throw when the delete failed, so it is tried again on the next run
     */
    default boolean delete(String path) {
        return false;
    }
}
