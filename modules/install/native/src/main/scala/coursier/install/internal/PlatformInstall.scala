package coursier.install.internal

import coursier.cache.ArchiveType
import coursier.cache.internal.{ArchiveEntry, PlatformUnArchiver}

import java.io.{BufferedInputStream, ByteArrayInputStream, File, InputStream}
import java.nio.file.Files
import java.time.Instant
import java.util.zip.ZipEntry

import scala.util.Using

private[install] object PlatformInstall {

  def isSslHandshakeFailure(t: Throwable): Boolean =
    t match {
      case _: coursier.cache.net.SSLHandshakeException => true
      case _                                           => false
    }

  def setLastModified(entry: ZipEntry, time: Instant): Unit =
    entry.setTime(time.toEpochMilli)

  def xzInputStream(is: InputStream): InputStream =
    PlatformUnArchiver.decompress(ArchiveType.Xz, is)

  /** Entries of a possibly compressed tar archive, along with a stream to read their content, only
    * valid until the next entry is read
    */
  def withTarEntries[T](
    archive: File,
    compression: ArchiveType.Tar
  )(
    f: Iterator[(TarEntry, InputStream)] => T
  ): T =
    Using.resource(Files.newInputStream(archive.toPath)) { fis =>
      val entries = PlatformUnArchiver.tarEntries(
        compression,
        new BufferedInputStream(fis, 64 * 1024)
      )
      f {
        entries.map { ent =>
          val is = ent.kind match {
            case ArchiveEntry.RegularFile(content) => content()
            case _                                 => new ByteArrayInputStream(Array.emptyByteArray)
          }
          (TarEntry(ent.name, ent.kind == ArchiveEntry.Directory), is)
        }
      }
    }
}
