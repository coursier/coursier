package coursier.paths

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.{FileChannel, FileLock}
import java.nio.charset.StandardCharsets
import java.nio.file.{AccessDeniedException, Files, Path}

import scala.util.Properties

/** Scala Native counterpart of the `coursier.paths.LockFiles` Java class of the `paths` module.
  *
  * Kept behaviourally identical to it, mark included, as both can lock the same files - see the
  * Java class for how this works.
  */
object LockFiles {

  private val deletedMark = "coursier-deleted-lock".getBytes(StandardCharsets.US_ASCII)

  def isDeleted(channel: FileChannel): Boolean =
    uninterrupted {
      channel.size() == deletedMark.length.toLong
    }

  def deleteAndRelease(lockFile: Path, channel: FileChannel, lock: FileLock): Unit =
    uninterrupted {
      try
        if (delete(lockFile))
          try channel.write(ByteBuffer.wrap(deletedMark), 0L)
          catch {
            case _: IOException =>
            // Disk full, say. What the lock was protecting went fine, don't fail for that.
          }
          finally if (channel.isOpen)
              lock.release()
    }

  // file channels get closed when used from an interrupted thread
  private def uninterrupted[T](f: => T): T = {
    val interrupted = Thread.interrupted()
    try f
    finally if (interrupted)
        Thread.currentThread().interrupt()
  }

  private def delete(lockFile: Path): Boolean =
    try {
      Files.deleteIfExists(lockFile)
      true
    }
    catch {
      // still there, so still fine to be locked by others
      case _: AccessDeniedException if Properties.isWin => false
    }
}
