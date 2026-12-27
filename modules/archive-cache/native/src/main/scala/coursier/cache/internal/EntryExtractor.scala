package coursier.cache.internal

import coursier.cache.internal.PlatformUnArchiver.ArchiverException

import java.io.{File, IOException, InputStream}
import java.nio.file.{Files, LinkOption, Path, Paths, StandardOpenOption}
import java.nio.file.attribute.{FileTime, PosixFilePermission}

import scala.jdk.CollectionConverters._
import scala.util.{Properties, Using}

/** Writes the entries of an archive in the directory of `linkChecker`
  *
  * Meant to behave like `AbstractUnArchiver#extractFile` of plexus-archiver, along with what
  * coursier mixes into it on the JVM: entries can't be written outside of it, including through
  * symbolic links of the archive, limits are enforced, and permissions are masked.
  *
  * Contrary to the former, hard links are supported (as copies), rather than extracted as empty
  * files.
  */
private[cache] final class EntryExtractor(
  archive: File,
  limits: ExtractionLimits,
  linkChecker: SymbolicLinkChecker,
  permissionMask: Int
) {

  private def exists(path: Path): Boolean =
    Files.exists(path, LinkOption.NOFOLLOW_LINKS)

  private def isDirectory(path: Path): Boolean =
    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)

  /** Whether to write an entry
    *
    * Like plexus-archiver does, files that already exist are only overwritten if they're older than
    * the entry. They're deleted beforehand, so that we never write through a symbolic link.
    */
  private def prepare(entry: ArchiveEntry, dest: Path): Boolean = {
    val write =
      !exists(dest) || {
        val formerLastModified = Files.getLastModifiedTime(dest, LinkOption.NOFOLLOW_LINKS).toMillis
        entry.lastModified.exists(_ > formerLastModified) && {
          if (isDirectory(dest))
            throw new ArchiverException(
              s"Cannot replace directory by file ${entry.name} of $archive"
            )
          Files.delete(dest)
          true
        }
      }
    if (write)
      Files.createDirectories(dest.getParent)
    write
  }

  private def writeFile(entry: ArchiveEntry, dest: Path, content: InputStream): Unit = {
    val is = limits.limit(content)
    Using.resource {
      Files.newOutputStream(dest, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    } { os =>
      val buf  = new Array[Byte](64 * 1024)
      var read = 0
      while ({
        read = is.read(buf)
        read >= 0
      })
        os.write(buf, 0, read)
    }
    for (time <- entry.lastModified)
      Files.setLastModifiedTime(dest, FileTime.fromMillis(time))
    if (!Properties.isWin)
      for (mode <- entry.mode)
        Files.setPosixFilePermissions(dest, EntryExtractor.permissions(mode & permissionMask))
  }

  def extract(entry: ArchiveEntry): Unit = {
    limits.newEntry()

    if (entry.name.isEmpty)
      throw new ArchiverException(s"Invalid entry name '${entry.name}' in $archive")

    val dest = linkChecker.locate(entry.name)

    entry.kind match {
      case ArchiveEntry.Directory =>
        // following links here is fine, `locate` checked where dest is, and links are checked
        // before being created
        if (!Files.isDirectory(dest))
          Files.createDirectories(dest)
      case ArchiveEntry.RegularFile(content) =>
        if (prepare(entry, dest))
          Using.resource(content())(writeFile(entry, dest, _))
      case ArchiveEntry.SymbolicLink(target) =>
        if (target.isEmpty)
          throw new ArchiverException(s"Invalid target for symbolic link ${entry.name} in $archive")
        if (target.length > EntryExtractor.maxLinkTargetLength)
          throw new ArchiverException(
            s"Symbolic link ${entry.name} in $archive has a target longer than " +
              s"${EntryExtractor.maxLinkTargetLength} bytes"
          )
        val targetPath = Paths.get(target)
        linkChecker.checkEntry(entry.name, targetPath)
        if (prepare(entry, dest))
          Files.createSymbolicLink(dest, targetPath)
      case ArchiveEntry.HardLink(targetName) =>
        val target = linkChecker.locate(targetName)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
          throw new ArchiverException(
            s"Hard link ${entry.name} -> $targetName in $archive doesn't point at an extracted file"
          )
        if (target != dest && prepare(entry, dest)) {
          Using.resource(Files.newInputStream(target))(writeFile(entry, dest, _))
          if (!Properties.isWin)
            Files.setPosixFilePermissions(dest, Files.getPosixFilePermissions(target))
        }
      case ArchiveEntry.Unsupported(description) =>
        throw new IOException(s"Unsupported entry ${entry.name} ($description)")
    }
  }
}

private[cache] object EntryExtractor {

  // Linux' PATH_MAX, like on the JVM
  private def maxLinkTargetLength = 4096

  // from the lowest bit to the highest one
  private val permissionBits = Seq(
    PosixFilePermission.OTHERS_EXECUTE,
    PosixFilePermission.OTHERS_WRITE,
    PosixFilePermission.OTHERS_READ,
    PosixFilePermission.GROUP_EXECUTE,
    PosixFilePermission.GROUP_WRITE,
    PosixFilePermission.GROUP_READ,
    PosixFilePermission.OWNER_EXECUTE,
    PosixFilePermission.OWNER_WRITE,
    PosixFilePermission.OWNER_READ
  )

  def permissions(mode: Int): java.util.Set[PosixFilePermission] =
    permissionBits.zipWithIndex
      .collect { case (perm, idx) if (mode & (1 << idx)) != 0 => perm }
      .toSet
      .asJava
}
