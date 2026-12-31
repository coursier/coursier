package coursier.cache.internal

import java.io.{Closeable, File, FileNotFoundException, IOException, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipException

import coursier.cache.internal.libarchive._

import scala.annotation.tailrec
import scala.scalanative.meta.LinktimeInfo.{isMac, isWindows}
import scala.scalanative.posix.locale
import scala.scalanative.runtime.{fromRawPtr, toRawPtr}
import scala.scalanative.runtime.Intrinsics.{castLongToRawPtr, castRawPtrToLong}
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Reads the entries of an archive with libarchive
  *
  * Not thread-safe.
  *
  * @param archive
  *   null for archives known to be empty, or once closed
  * @param source
  *   what libarchive reads the archive from, if it's not a file
  */
private[coursier] final class ArchiveReader private (
  private var archive: Archive,
  format: ArchiveReader.Format,
  source: Option[ArchiveReader.Source]
) extends Closeable {
  import ArchiveReader._

  // to detect that the content of an entry is read after having moved to another one
  private var position = 0L

  private def fail(): Nothing =
    throw source.flatMap(source0 => Option(source0.failure)).getOrElse {
      val error = format.error(errorMessage(archive).getOrElse("unknown error"))
      // not to be mistaken for invalid archives, that can be deleted from the cache
      if (isSystemError(archive_errno(archive))) new IOException(error.getMessage)
      else error
    }

  /** The next entry, whose content can only be read before `next` is called again */
  def next(): Option[ArchiveEntry] =
    if (archive == null) None
    else {
      position += 1L
      nextHeader(stackalloc[Entry]())
    }

  @tailrec
  private def nextHeader(entry: Ptr[Entry]): Option[ArchiveEntry] =
    withUtf8Locale(archive_read_next_header(archive, entry)) match {
      case `endOfFile` => None
      // the table with the long names of GNU ar archives, not an actual entry
      case `ok` if format == Ar && fromCString(archive_entry_pathname(!entry)) == "//" =>
        nextHeader(entry)
      case `ok` => Some(toEntry(!entry))
      // Things that differ between the central directory of zip archives and the header of an
      // entry, like its CRC, are only reported this way. For other formats, these are about names
      // whose encoding is invalid, that we get as is.
      case `warning` if format != Zip => Some(toEntry(!entry))
      case _                          => fail()
    }

  /** Whether the current entry of a zip archive isn't compressed */
  def isStored: Boolean =
    // like "ZIP 2.0 (uncompressed)", libarchive has no other way to know that
    archive != null && fromCString(archive_format_name(archive)).endsWith("(uncompressed)")

  private def toEntry(entry: Entry): ArchiveEntry = {
    val name = string(archive_entry_pathname(entry), archive_entry_pathname_w(entry))
      .getOrElse(throw format.error("entry with no name, or an invalid one"))
    val hardLinkOpt = string(archive_entry_hardlink(entry), archive_entry_hardlink_w(entry))
    val kind = hardLinkOpt.map(ArchiveEntry.HardLink(_)).getOrElse {
      (archive_entry_filetype(entry).toInt & fileTypeMask) match {
        case `regularFile` =>
          val position0 = position
          ArchiveEntry.RegularFile(() => new Content(position0))
        case `directory` => ArchiveEntry.Directory
        case `symbolicLink` =>
          val target = string(archive_entry_symlink(entry), archive_entry_symlink_w(entry))
          ArchiveEntry.SymbolicLink(target.getOrElse(""))
        case `characterDevice` | `blockDevice` => ArchiveEntry.Unsupported("device")
        case `fifo`                            => ArchiveEntry.Unsupported("FIFO")
        case other => ArchiveEntry.Unsupported(s"file type 0${other.toOctalString}")
      }
    }
    ArchiveEntry(
      name = name,
      kind = kind,
      size =
        if (archive_entry_size_is_set(entry) == 0) None
        else Some(archive_entry_size(entry)),
      lastModified =
        if (archive_entry_mtime_is_set(entry) == 0) None
        else
          Some {
            archive_entry_mtime(entry) * 1000L + archive_entry_mtime_nsec(entry).toLong / 1000000L
          },
      // zip entries don't always have permissions, those of other formats do
      mode = Some(archive_entry_perm(entry).toInt & 0xfff).filter(_ != 0 || format != Zip)
    )
  }

  private final class Content(position0: Long) extends InputStream {
    private val singleByte = new Array[Byte](1)
    def read(): Int =
      if (read(singleByte, 0, 1) < 0) -1 else singleByte(0) & 0xff
    override def read(b: Array[Byte], off: Int, len: Int): Int = {
      if (off < 0 || len < 0 || len > b.length - off)
        throw new IndexOutOfBoundsException
      if (archive == null || position != position0)
        throw new IOException("Stream closed")
      if (len == 0) 0
      else {
        val read = archive_read_data(archive, b.at(off), len.toCSize).toLong
        if (read < 0L) fail()
        else if (read == 0L) -1
        else read.toInt
      }
    }
  }

  def close(): Unit =
    if (archive != null) {
      archive_read_free(archive)
      archive = null
      source.foreach(_.close())
    }
}

private[coursier] object ArchiveReader {

  sealed abstract class Format(name: String) extends Product with Serializable {
    def error(message: String): IOException =
      new IOException(s"Cannot read $name archive: $message")
  }

  /** All tar variants, uncompressed */
  case object Tar extends Format("tar")

  case object Ar extends Format("ar")

  /** Read from the central directory, so that there can be data before the archive, like the
    * scripts coursier launchers start with
    */
  case object Zip extends Format("zip") {
    override def error(message: String): IOException =
      new ZipException(s"Cannot read zip archive: $message")
  }

  /** Compressed content, that's not an archive: has a single entry, or none if there's no content
    */
  private final case class Raw(filter: Filter) extends Format(filter.name) {
    override def error(message: String): IOException = filter.error(message)
  }

  /** Compression format
    *
    * @param startLength
    *   size that all compressed streams have at least, libarchive sees some of the smaller ones as
    *   having no content
    */
  sealed abstract class Filter(val name: String, val code: Int, val startLength: Int)
      extends Product with Serializable {

    /** For formats where libarchive sees anything else as having no content */
    def isValidStart(start: Array[Byte]): Boolean = true

    def error(message: String): IOException =
      new IOException(s"Invalid $name data: $message")
  }

  case object Xz   extends Filter("xz", 6, 1)
  case object Zstd extends Filter("zstd", 14, 1)
  case object Bzip2 extends Filter("bzip2", 2, 14) {
    // "BZh", the block size, then either the start of a block or the end of the stream
    private def blockStart = Seq(0x31, 0x41, 0x59, 0x26, 0x53, 0x59).map(_.toByte)
    private def streamEnd  = Seq(0x17, 0x72, 0x45, 0x38, 0x50, 0x90).map(_.toByte)
    override def isValidStart(start: Array[Byte]): Boolean = {
      val validBlockSize = start(3) >= '1' && start(3) <= '9'
      start.startsWith("BZh".getBytes(StandardCharsets.UTF_8)) && validBlockSize &&
      (start.startsWith(blockStart, 4) || start.startsWith(streamEnd, 4))
    }
  }

  /** Decompresses `is`, whose content is the one of the only entry, if any */
  def decompress(filter: Filter, is: InputStream): ArchiveReader =
    apply(Raw(filter), is)

  /** Reads a tar or ar archive
    *
    * Closing the reader doesn't close `is`, that may be read further than the end of the archive.
    */
  def apply(format: Format, is: InputStream): ArchiveReader = {
    val source = new StreamSource(is)
    open(format, Some(source)) { archive =>
      archive_read_open(archive, source.clientData, null, readCallback, null)
    }
  }

  def zip(file: File): ArchiveReader = {
    if (!file.exists())
      throw new FileNotFoundException(file.getPath)
    if (file.length() <= maxEmptyZipSize && isEmptyZip(Files.readAllBytes(file.toPath)))
      new ArchiveReader(null, Zip, None)
    else
      open(Zip, None) { archive =>
        val blockSize = (64 * 1024).toCSize
        Zone.acquire { implicit z =>
          if (isWindows)
            archive_read_open_filename_w(archive, toCWideStringUTF16LE(file.getPath), blockSize)
          else {
            val path = toCString(file.getPath, StandardCharsets.UTF_8)
            archive_read_open_filename(archive, path, blockSize)
          }
        }
      }
  }

  def zip(content: Array[Byte]): ArchiveReader =
    if (isEmptyZip(content))
      new ArchiveReader(null, Zip, None)
    else
      open(Zip, Some(new MemorySource(content)))(openMemory(_, content))

  /** Whether some content starts with the header of a tar entry */
  def isTar(start: Array[Byte]): Boolean =
    // libarchive also accepts the end of tar archives, that has zeros
    start.headOption.exists(_ != 0) && {
      val archive = newArchive(Tar)
      try openMemory(archive, start) == ok
      finally archive_read_free(archive)
    }

  private def openMemory(archive: Archive, content: Array[Byte]): CInt =
    if (content.isEmpty) archive_read_open_memory(archive, null, 0.toCSize)
    else archive_read_open_memory(archive, content.at(0), content.length.toCSize)

  // libarchive only finds the end of the central directory if there's something before it
  private def emptyZipSize = 22
  // with a comment
  private def maxEmptyZipSize = emptyZipSize + 0xffff
  private def isEmptyZip(content: Array[Byte]): Boolean =
    content.length >= emptyZipSize && content.length <= maxEmptyZipSize &&
    content.startsWith(Array[Byte]('P', 'K', 5, 6)) &&
    content.slice(4, 20).forall(_ == 0) && {
      val commentSize = (content(20) & 0xff) | ((content(21) & 0xff) << 8)
      content.length == emptyZipSize + commentSize
    }

  private def newArchive(format: Format): Archive = {
    val archive = archive_read_new()
    if (archive == null)
      throw new OutOfMemoryError("Cannot allocate libarchive reader")
    format match {
      case Tar =>
        archive_read_support_format_tar(archive)
        // for empty files
        archive_read_support_format_empty(archive)
        // on by default on macOS, hides the ._* files that archives created there can have
        archive_read_set_format_option(archive, c"tar", c"mac-ext", null)
      case Ar =>
        archive_read_support_format_ar(archive)
      case Zip =>
        archive_read_support_format_zip_seekable(archive)
      case Raw(filter) =>
        archive_read_support_format_raw(archive)
        archive_read_support_format_empty(archive)
        if (archive_read_append_filter(archive, filter.code) < warning) {
          val message = errorMessage(archive).getOrElse("unknown error")
          archive_read_free(archive)
          throw filter.error(message)
        }
    }
    // elsewhere, names are left as is, or converted to the encoding of the locale, that
    // withUtf8Locale sets
    if (isWindows)
      if (format == Tar || format == Zip)
        archive_read_set_format_option(archive, null, c"hdrcharset", c"UTF-8")
    archive
  }

  private def open(format: Format, source: Option[Source])(f: Archive => CInt): ArchiveReader = {
    var readerOpt = Option.empty[ArchiveReader]
    var success   = false
    try {
      val reader = new ArchiveReader(newArchive(format), format, source)
      readerOpt = Some(reader)
      val res = withUtf8Locale(f(reader.archive))
      // Upon errors in the first bytes, opening can succeed, with the archive being seen as empty
      val seenAsEmpty =
        source.exists(_.failure != null) ||
        (format != Zip && errorMessage(reader.archive).nonEmpty)
      if (res != ok || seenAsEmpty)
        reader.fail()
      success = true
      reader
    }
    finally
      if (!success)
        readerOpt match {
          case Some(reader) => reader.close()
          case None         => source.foreach(_.close())
        }
  }

  /** Whether an error is about reading the archive, rather than about its content
    *
    * libarchive uses errno values for both. Those for the content are EINVAL, and either EILSEQ or
    * EFTYPE, that are above the ones of common system errors on all platforms.
    */
  private def isSystemError(errno: Int): Boolean =
    errno > 0 && errno <= 40 && errno != 22

  private def errorMessage(archive: Archive): Option[String] =
    Option(archive_error_string(archive)).map(fromCString(_, StandardCharsets.UTF_8))

  private final val ok        = 0
  private final val endOfFile = 1
  private final val warning   = -20

  private final val fileTypeMask    = 0xf000 // 0170000
  private final val symbolicLink    = 0xa000 // 0120000
  private final val regularFile     = 0x8000 // 0100000
  private final val blockDevice     = 0x6000 // 0060000
  private final val directory       = 0x4000 // 0040000
  private final val characterDevice = 0x2000 // 0020000
  private final val fifo            = 0x1000 // 0010000

  private def string(str: => CString, wideStr: => Ptr[CChar16]): Option[String] =
    if (isWindows)
      Option(wideStr).map { ptr =>
        val b   = new StringBuilder
        var idx = 0
        while (ptr(idx).toInt != 0) {
          b.append(ptr(idx).toInt.toChar)
          idx += 1
        }
        b.result()
      }
    else if (isMac)
      Option(str).map(ptr => MacNames.composed(fromCString(ptr, StandardCharsets.UTF_8)))
    else
      Option(str).map(fromCString(_, StandardCharsets.UTF_8))

  private lazy val utf8Locale: locale.locale_t =
    Iterator(c"C.UTF-8", c"en_US.UTF-8", c"UTF-8")
      .map(locale.newlocale(locale.LC_CTYPE_MASK, _, null))
      .find(_ != null)
      .orNull

  /** Runs `f` with a locale using UTF-8, for the current thread only
    *
    * libarchive converts names known to be in UTF-8 to the encoding of the locale. Scala Native
    * applications use the C one, that can't represent non-ASCII characters.
    */
  private def withUtf8Locale[T](f: => T): T =
    if (isWindows) f
    else if (utf8Locale == null) f
    else {
      val former = locale.uselocale(utf8Locale)
      try f
      finally locale.uselocale(former)
    }

  /** What libarchive reads an archive from
    *
    * [[ArchiveReader]] keeps these reachable, along with the arrays libarchive has pointers to (the
    * GC doesn't move them)
    */
  private sealed abstract class Source {
    def failure: Throwable
    def close(): Unit
  }

  private final class MemorySource(var content: Array[Byte]) extends Source {
    def failure: Throwable = null
    def close(): Unit      = content = null
  }

  private final class StreamSource(is: InputStream) extends Source {
    private val buffer     = new Array[Byte](64 * 1024)
    private val id         = nextId.incrementAndGet()
    var failure: Throwable = null

    streams.put(id, this)

    def clientData: Ptr[Byte] = fromRawPtr[Byte](castLongToRawPtr(id))

    /** Exceptions can't go through libarchive, so they're kept, and thrown once it returned */
    def read(data: Ptr[Ptr[Byte]]): Int =
      try {
        var read = 0
        while (read == 0)
          read = is.read(buffer, 0, buffer.length)
        !data = buffer.at(0)
        math.max(read, 0)
      }
      catch {
        case t: Throwable =>
          failure = t
          -1
      }

    def close(): Unit =
      streams.remove(id)
  }

  private val nextId  = new AtomicLong
  private val streams = new ConcurrentHashMap[Long, StreamSource]

  private val readCallback: ReadCallback =
    CFuncPtr3.fromScalaFunction[Archive, Ptr[Byte], Ptr[Ptr[Byte]], CSSize] {
      (_, clientData, data) =>
        val source = streams.get(castRawPtrToLong(toRawPtr(clientData)))
        (if (source == null) -1 else source.read(data)).toCSSize
    }
}
