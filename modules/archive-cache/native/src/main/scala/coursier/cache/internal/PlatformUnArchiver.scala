package coursier.cache.internal

import coursier.cache.ArchiveType

import java.io.{BufferedInputStream, File, IOException, InputStream}
import java.nio.file.Files

import scala.util.Using

/** Reads and extracts archives, without the Java libraries the JVM relies on */
private[coursier] object PlatformUnArchiver {

  class ArchiverException(message: String, cause: Throwable)
      extends RuntimeException(message, cause) {
    def this(message: String) = this(message, null)
  }

  private def gzipMimeType        = "application/gzip"
  private def xzMimeType          = "application/x-xz"
  private def zipMimeType         = "application/zip"
  private def tarMimeType         = "application/x-tar"
  private def unrecognizedContent = "application/octet-stream"

  private def tarHeaderSize = 512

  private final class TarReader(is: InputStream) {
    private val reader = ArchiveReader(ArchiveReader.Tar, is)
    def next(): Option[ArchiveEntry] = {
      val entryOpt = reader.next()
      if (entryOpt.isEmpty)
        reader.close()
      entryOpt
    }
  }

  /** Guesses the MIME type of a stream from its first bytes */
  def detectMimeType(is: InputStream): String = {
    val header = is.readNBytes(tarHeaderSize)
    def startsWith(bytes: Int*): Boolean =
      header.startsWith(bytes.map(_.toByte))
    if (startsWith(0x1f, 0x8b)) gzipMimeType
    else if (startsWith(0xfd, '7', 'z', 'X', 'Z', 0)) xzMimeType
    else if (startsWith('P', 'K', 3, 4) || startsWith('P', 'K', 5, 6)) zipMimeType
    else if (ArchiveReader.isTar(header)) tarMimeType
    else unrecognizedContent
  }

  /** Entries of a possibly compressed tar archive */
  def tarEntries(archiveType: ArchiveType.Tar, is: InputStream): Iterator[ArchiveEntry] = {
    val reader = new TarReader(decompressTar(archiveType, is))
    Iterator.continually(reader.next()).takeWhile(_.nonEmpty).flatten
  }

  private def entries(reader: ArchiveReader): Iterator[ArchiveEntry] =
    Iterator.continually(reader.next()).takeWhile(_.nonEmpty).flatten

  private def unsupported(compression: String): Nothing =
    throw new ArchiverException(s"$compression compression is not supported by this launcher")

  def decompress(archiveType: ArchiveType.Compressed, is: InputStream): InputStream =
    archiveType match {
      case ArchiveType.Gzip => PlatformGzip.inputStream(is, 64 * 1024)
      case ArchiveType.Xz   => unsupported("xz")
    }

  def decompressTar(tar: ArchiveType.Tar, is: InputStream): InputStream =
    tar match {
      case ArchiveType.Tar  => is
      case ArchiveType.Tgz  => PlatformGzip.inputStream(is, 64 * 1024)
      case ArchiveType.Tbz2 => unsupported("bzip2")
      case ArchiveType.Txz  => unsupported("xz")
      case ArchiveType.Tzst => unsupported("zstd")
    }

  /** Reads a tar stream up to its end, calling `onEntry` for each of its entries */
  def readTarEntries(is: InputStream)(onEntry: => Unit): Unit = {
    Using.resource(ArchiveReader(ArchiveReader.Tar, is)) { reader =>
      entries(reader).foreach(_ => onEntry)
    }
    // There can be some padding after the end-of-archive marker, and programs writing to the other
    // end of the stream (or reading it, if it's copied)
    val buf = new Array[Byte](16 * 1024)
    while (is.read(buf) >= 0) {}
  }

  def extract(
    archiveType: ArchiveType,
    archive: File,
    destDir: File,
    limits: ExtractionLimits,
    linkChecker: SymbolicLinkChecker,
    permissionMask: Int
  ): Unit = {
    val extractor = new EntryExtractor(archive, limits, linkChecker, permissionMask)

    def withInputStream(f: InputStream => Unit): Unit =
      Using.resource(Files.newInputStream(archive.toPath)) { fis =>
        f(new BufferedInputStream(fis, 64 * 1024))
      }

    try
      archiveType match {
        case c: ArchiveType.Compressed =>
          sys.error(s"Should not happen: $c is not a multi-file archive type")
        case ArchiveType.Zip =>
          Using.resource(ArchiveReader.zip(archive)) { reader =>
            entries(reader).foreach(extractor.extract)
          }
        case ArchiveType.Ar =>
          withInputStream { is =>
            Using.resource(ArchiveReader(ArchiveReader.Ar, is)) { reader =>
              entries(reader).foreach(extractor.extract)
            }
          }
        case tar: ArchiveType.Tar =>
          withInputStream { is =>
            tarEntries(tar, is).foreach(extractor.extract)
          }
      }
    catch {
      case ex: IOException =>
        throw new ArchiverException(s"Error while expanding $archive: ${ex.getMessage}", ex)
    }
  }
}
