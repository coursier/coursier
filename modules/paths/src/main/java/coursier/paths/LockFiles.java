package coursier.paths;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Lock files that get deleted once they are not needed anymore
 *
 * Deleting a lock file is not harmless: others may have opened it, and be waiting for its lock. If
 * they then get the lock of the deleted file, they don't exclude those that come next, who create
 * and lock a new file at the same path.
 *
 * To prevent that, a lock file is deleted while its lock is still held, and is then marked as
 * deleted, by writing to it via the channel we have on it. Those getting its lock later on
 * must check for that mark with {@link #isDeleted}, and open the file at that path again if it is
 * there.
 *
 * Files are marked after having been deleted, never before, so that a process stopped in between
 * can't leave a marked file behind, that nobody would be able to lock.
 */
public final class LockFiles {

    private LockFiles() {}

    // Only the size of the lock file is checked (they are empty otherwise), so that channels don't
    // need to be opened for reading.
    private static final byte[] DELETED_MARK = "coursier-deleted-lock".getBytes(StandardCharsets.US_ASCII);

    private static final boolean isWindows =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows");

    /**
     * Whether the lock file {@code channel} was opened on has been deleted by {@link #deleteAndRelease}
     *
     * To be called with the lock held. If this returns true, that lock protects nothing: release
     * it, and open the lock file again.
     */
    public static boolean isDeleted(FileChannel channel) throws IOException {
        // file channels get closed when used from an interrupted thread
        boolean interrupted = Thread.interrupted();
        try {
            return channel.size() == DELETED_MARK.length;
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    /**
     * Deletes a lock file, and releases its lock
     *
     * @param lockFile path of the lock file
     * @param channel channel opened for writing on lockFile
     * @param lock lock held on channel
     */
    public static void deleteAndRelease(Path lockFile, FileChannel channel, FileLock lock) throws IOException {
        // file channels get closed when used from an interrupted thread
        boolean interrupted = Thread.interrupted();
        try {
            if (delete(lockFile))
                try {
                    channel.write(ByteBuffer.wrap(DELETED_MARK), 0L);
                } catch (IOException ex) {
                    // Disk full, say. What the lock was protecting went fine, don't fail for that.
                }
        } finally {
            try {
                if (channel.isOpen())
                    lock.release();
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean delete(Path lockFile) throws IOException {
        try {
            Files.deleteIfExists(lockFile);
            return true;
        } catch (AccessDeniedException ex) {
            if (!isWindows)
                throw ex;
            // still there, so still fine to be locked by others
            return false;
        }
    }
}
