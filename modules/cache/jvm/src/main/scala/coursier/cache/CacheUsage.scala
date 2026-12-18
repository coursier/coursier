package coursier.cache

import java.io.IOException
import java.nio.file.{
  DirectoryNotEmptyException,
  FileAlreadyExistsException,
  Files,
  LinkOption,
  Path
}
import java.nio.file.attribute.{BasicFileAttributes, FileTime}
import java.time.Instant

import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** Records when the directories of the cache were last used, and removes the ones that weren't used
  * for a while
  *
  * Each directory of the cache that a file is fetched from gets a [[markerName]] file, whose last
  * modified time is the last time a file of that directory was fetched (as a cache hit or a
  * download). Directories are kept or removed as a whole, which keeps the auxiliary files of an
  * artifact (its checksums, `.checked` files, …) along with it.
  */
private[coursier] object CacheUsage {

  val markerName: String = ".last-used"

  /** Records the directory of `file` as used at `now`, if `file` is under `location`
    *
    * Best-effort: errors, like a read-only cache, are ignored.
    */
  def markUsed(location: Path, file: Path, now: Instant): Unit =
    try {
      val root = location.toAbsolutePath.normalize()
      val dir  = file.toAbsolutePath.normalize().getParent
      if (dir != null && dir.startsWith(root) && dir != root) {
        val marker = dir.resolve(markerName)
        try Files.createFile(marker)
        catch {
          case _: FileAlreadyExistsException =>
        }
        Files.setLastModifiedTime(marker, FileTime.from(now))
      }
    }
    catch {
      case NonFatal(_) =>
    }

  /** Records the directories of `files` as used at `now`, stopping at the first file that doesn't
    * exist
    *
    * @return
    *   whether all of `files` exist
    */
  def markUsed(location: Path, files: Seq[Path], now: Instant): Boolean =
    files.forall { file =>
      Files.exists(file) && {
        markUsed(location, file, now)
        true
      }
    }

  final case class PruneResult(removedFiles: Int, removedBytes: Long)

  /** Removes the directories under `location` that weren't used since `cutoff`
    *
    * For directories without a [[markerName]] file, like the ones only used by older versions of
    * coursier, the last access times of their files are used instead. Depending on the file system,
    * these might not be updated (`noatime`), in which case such directories are removed even if
    * they're used. Don't run this while other processes use the cache, as it could remove files
    * they're downloading.
    *
    * @param dryRun
    *   only compute what would be removed, without removing anything
    */
  def prune(location: Path, cutoff: Instant, dryRun: Boolean): PruneResult = {
    var removedFiles = 0
    var removedBytes = 0L

    def isUnused(dir: Path): Boolean = {
      val marker = dir.resolve(markerName)
      if (Files.isRegularFile(marker))
        Files.getLastModifiedTime(marker).toInstant.isBefore(cutoff)
      else
        // Not recorded as used: fall back on the access times of its files
        !anyFileAccessedSince(dir)
    }

    def anyFileAccessedSince(dir: Path): Boolean = {
      val stream = Files.newDirectoryStream(dir)
      try
        stream.asScala.exists { f =>
          val attrs = Files.readAttributes(f, classOf[BasicFileAttributes])
          attrs.isRegularFile && !attrs.lastAccessTime.toInstant.isBefore(cutoff)
        }
      finally stream.close()
    }

    def pruneDir(dir: Path, unused: Boolean): Unit = {
      // what can't be read is left as is
      val streamOpt =
        try Some(Files.newDirectoryStream(dir))
        catch {
          case _: IOException => None
        }
      for (stream <- streamOpt)
        try
          for (entry <- stream.asScala)
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS))
              pruneDir(entry, isUnused(entry))
            else if (unused) {
              if (entry.getFileName.toString != markerName) {
                removedFiles += 1
                removedBytes += Files.size(entry)
              }
              if (!dryRun)
                Files.deleteIfExists(entry)
            }
        finally stream.close()
      if (unused && !dryRun)
        try Files.delete(dir)
        catch {
          case _: DirectoryNotEmptyException =>
        }
    }

    if (Files.isDirectory(location))
      pruneDir(location, unused = false)

    PruneResult(removedFiles, removedBytes)
  }
}
