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
     *
     * <p>Every call must return a new path, also for content or a name
     * stored before. The retention purge deletes a file with the last
     * attachment row that has its path, and it cannot see an upload whose
     * row is not saved yet.
     */
    String put(String filename, byte[] content, String contentType);

    /**
     * Delete the file at a path {@link #put} returned, for the data
     * retention purge. Deleting a file that is already gone succeeds.
     *
     * <p>Called once for a path, when no attachment row has it any more.
     *
     * @return true when the file is gone; false when this storage does not
     *     delete files (the default) or the path is not one of its own.
     *     Throw when the delete failed, so it is tried again on the next run
     */
    default boolean delete(String path) {
        return false;
    }
}
