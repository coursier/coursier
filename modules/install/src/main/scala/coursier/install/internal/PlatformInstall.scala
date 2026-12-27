package coursier.install.internal

import coursier.cache.ArchiveType
import org.apache.commons.compress.archivers.{
  ArchiveEntry,
  ArchiveInputStream,
  ArchiveStreamFactory
}
import org.apache.commons.compress.compressors.CompressorStreamFactory
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream

import java.io.{BufferedInputStream, File, InputStream}
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.zip.ZipEntry

private[install] object PlatformInstall {

  def isSslHandshakeFailure(t: Throwable): Boolean =
    t match {
      case _: javax.net.ssl.SSLHandshakeException => true
      case _                                      => false
    }

  def setLastModified(entry: ZipEntry, time: Instant): Unit =
    entry.setLastModifiedTime(FileTime.from(time))

  def xzInputStream(is: InputStream): InputStream =
    new XZCompressorInputStream(new BufferedInputStream(is, 64 * 1024))

  /** Entries of a possibly compressed tar archive, along with a stream to read their content, only
    * valid until the next entry is read
    */
  def withTarEntries[T](
    archive: File,
    compression: ArchiveType.Tar
  )(
    f: Iterator[(TarEntry, InputStream)] => T
  ): T = {

    val methodOpt = compression match {
      case ArchiveType.Tar  => None
      case ArchiveType.Tgz  => Some(CompressorStreamFactory.GZIP)
      case ArchiveType.Tbz2 => Some(CompressorStreamFactory.BZIP2)
      case ArchiveType.Txz  => Some(CompressorStreamFactory.XZ)
      case ArchiveType.Tzst => Some(CompressorStreamFactory.ZSTANDARD)
    }

    // https://alexwlchan.net/2019/09/unpacking-compressed-archives-in-scala/
    var fis: InputStream = null
    try {
      fis = Files.newInputStream(archive.toPath)
      val uncompressedInputStream = methodOpt match {
        case Some(method) =>
          new CompressorStreamFactory().createCompressorInputStream(
            method,
            if (fis.markSupported()) fis
            else new BufferedInputStream(fis)
          )
        case None =>
          fis
      }
      val archiveInputStream: ArchiveInputStream[_ <: ArchiveEntry] =
        new ArchiveStreamFactory().createArchiveInputStream(
          if (uncompressedInputStream.markSupported()) uncompressedInputStream
          else new BufferedInputStream(uncompressedInputStream)
        )

      // Entries before the wanted one are skipped, not written anywhere: archives with lots of
      // them only cost CPU time
      var nextEntryOrNull: ArchiveEntry = null

      val it: Iterator[(ArchiveEntry, InputStream)] =
        new Iterator[(ArchiveEntry, InputStream)] {
          def hasNext: Boolean = {
            if (nextEntryOrNull == null)
              nextEntryOrNull = archiveInputStream.getNextEntry
            nextEntryOrNull != null
          }
          def next(): (ArchiveEntry, InputStream) = {
            assert(hasNext)
            val value: (ArchiveEntry, InputStream) = (nextEntryOrNull, archiveInputStream)
            nextEntryOrNull = null
            value
          }
        }

      f(it.map { case (ent, is) => (TarEntry(ent.getName, ent.isDirectory), is) })
    }
    finally if (fis != null)
        fis.close()
  }
}
