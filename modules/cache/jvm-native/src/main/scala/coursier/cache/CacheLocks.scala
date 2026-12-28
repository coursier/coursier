package coursier.cache

import java.io.{File, IOException}
import java.nio.channels.{FileChannel, FileLock, OverlappingFileLockException}
import java.nio.file.{AccessDeniedException, LinkOption, Path, StandardOpenOption}
import java.util.concurrent.{Callable, ConcurrentHashMap}

import coursier.cache.internal.Retry
import coursier.paths.{CachePath, LockFiles, Util}

import scala.annotation.tailrec
import scala.concurrent.duration.DurationInt
import scala.util.Properties

object CacheLocks {

  /** Should be acquired when doing operations changing the file structure of the cache (creating
    * new directories, creating / acquiring locks, ...), so that these don't hinder each other.
    *
    * Should hopefully address some transient errors seen on the CI of ensime-server.
    */
  def withStructureLock[T](cache: File)(f: => T): T =
    CachePath.withStructureLock(cache, new Callable[T] { def call() = f })

  def withStructureLock[T](cache: Path)(f: => T): T =
    CachePath.withStructureLock(cache, new Callable[T] { def call() = f })

  def withLockOr[T](
    cache: File,
    file: File
  )(
    f: => T,
    ifLocked: => Option[T]
  ): T =
    withLockOr(
      cache,
      file,
      Retry(4, 100.milliseconds, 2.0)
    )(f, ifLocked)

  def withLockOr[T](
    cache: File,
    file: File,
    retry: Retry
  )(
    f: => T,
    ifLocked: => Option[T]
  ): T = {

    val lockFile = CachePath.lockFile(file).toPath

    def openLockFile(): FileChannel = withStructureLock(cache) {
      Util.createDirectories(lockFile.getParent)
      retry.retry {
        // not following symbolic links, so that a link planted here by someone else having
        // write access to the cache can't make us create or open another file
        Util.deleteIfSymbolicLink(lockFile)
        FileChannel.open(
          lockFile,
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
          LinkOption.NOFOLLOW_LINKS
        )
      } {
        case _: AccessDeniedException if Properties.isWin =>
      }
    }

    var channel = openLockFile()

    @tailrec
    def loop(): T = {

      val resOpt = {
        var lock: FileLock = null
        try {
          // kind of meh…
          // same workaround as https://github.com/sbt/launcher/blob/24b07ded3edab14f574cbfb2064e6e30cc048618/launcher-implementation/src/main/scala/xsbt/boot/Locks.scala#L55-L71
          // for those pesky "Resource deadlock avoided" errors
          var deadlockAvoided = false

          lock =
            try channel.tryLock()
            catch {
              case _: OverlappingFileLockException =>
                null
              case _: AccessDeniedException if Properties.isWin =>
                null
              case ex: IOException if ex.getMessage == "Resource deadlock avoided" =>
                deadlockAvoided = true
                Thread.sleep(200L)
                null
            }

          if (deadlockAvoided)
            None
          else if (lock == null)
            ifLocked
          else if (LockFiles.isDeleted(channel)) {
            // The former owner of the lock deleted that file since we opened it. Others may have
            // created and locked a new one since then, so that's the one we need the lock of.
            lock.release()
            lock = null
            channel.close()
            channel = null
            channel = openLockFile()
            None
          }
          else
            try Some(f)
            finally {
              val lock0 = lock
              lock = null
              LockFiles.deleteAndRelease(lockFile, channel, lock0)
              channel.close()
              channel = null
            }
        }
        finally if (lock != null)
            lock.release()
      }

      resOpt match {
        case Some(res) => res
        case None =>
          loop()
      }
    }

    try loop()
    finally if (channel != null)
        channel.close()
  }

  def withLockFor[T](
    cache: File,
    file: File
  )(f: => Either[ArtifactError, T]): Either[ArtifactError, T] =
    withLockOr(cache, file)(f, Some(Left(new ArtifactError.Locked(file))))

  private val urlLocks           = new ConcurrentHashMap[String, Object]
  private val urlLockDummyObject = new Object

  /** Runs `f`, unless another thread of this JVM is already downloading `file`
    *
    * This goes by the file rather than by its URL: when the same URL is downloaded to several cache
    * directories, waiting for one of these downloads doesn't make the file appear in the others.
    *
    * @param file
    *   where the file is downloaded to in the cache
    */
  private[cache] def withDownloadLock[T](file: File)(f: => T): Option[T] =
    // canonical path, as the same cache directory can be reached via symbolic links
    withUrlLock(file.getCanonicalPath)(f)

  def withUrlLock[T](url: String)(f: => T): Option[T] = {

    val prev = urlLocks.putIfAbsent(url, urlLockDummyObject)

    if (prev == null)
      try Some(f)
      finally urlLocks.remove(url)
    else
      None
  }

}
