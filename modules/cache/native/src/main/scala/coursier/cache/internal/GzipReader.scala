package coursier.cache.internal

import java.io.{EOFException, IOException, InputStream}
import java.util.zip.ZipException

import scala.scalanative.meta.LinktimeInfo.isWindows
import scala.scalanative.unsafe._

/** Decompresses gzip streams, with one or several members, via the gzip support of zlib
  *
  * zlib reads the gzip headers, and checks the CRC and size of the content.
  *
  * The `GZIPInputStream` of Scala Native silently stops at the end of the first member (Alpine
  * packages have several of them, for example), and doesn't throw the same exceptions as the JVM
  * one upon corrupted content. libarchive, that we read archives with, doesn't check CRCs.
  */
private[coursier] final class GzipReader(is: InputStream, bufferSize: Int) extends InputStream {
  import GzipReader._

  // The first byte is only used when the start of a member is split between two reads, see nextMember
  private val buf  = new Array[Byte](1 + bufferSize)
  private var pos  = 0
  private var end  = 0
  private var done = false

  private var stream = gzip.coursier_gzip_new()
  if (stream == null)
    throw new IOException("Cannot initialize zlib")

  private def release(): Unit = {
    done = true
    if (stream != null) {
      gzip.coursier_gzip_free(stream)
      stream = null
    }
  }

  /** Whether there's something left to read, after having filled the buffer if it was empty */
  private def fill(): Boolean =
    pos < end || {
      pos = 1
      end = 1
      var read = 0
      while (read == 0)
        read = is.read(buf, 1, bufferSize)
      if (read > 0)
        end += read
      read > 0
    }

  /** Called at the end of a member
    *
    * Like GZIPInputStream on the JVM, ignores anything but another member after it.
    */
  private def nextMember(): Boolean =
    fill() && (buf(pos) & 0xff) == magic1 && {
      pos += 1
      fill() && (buf(pos) & 0xff) == magic2
    } && {
      gzip.coursier_gzip_reset(stream)
      // put the first byte back, it may not be in the buffer anymore
      pos -= 1
      buf(pos) = magic1.toByte
      true
    }

  def read(): Int = {
    val b = new Array[Byte](1)
    if (read(b, 0, 1) < 0) -1 else b(0) & 0xff
  }

  override def read(b: Array[Byte], off: Int, len: Int): Int = {
    if (off < 0 || len < 0 || len > b.length - off)
      throw new IndexOutOfBoundsException
    if (len == 0) 0
    else {
      val inputLength  = stackalloc[CInt]()
      val outputLength = stackalloc[CInt]()
      var read         = 0
      while (read == 0 && !done) {
        // zlib can still have some output for us once it's been given all the input
        val hasInput = fill()
        !inputLength = end - pos
        !outputLength = len
        val input = if (hasInput) buf.at(pos) else null
        val res =
          gzip.coursier_gzip_inflate(stream, input, inputLength, b.at(off), outputLength)
        pos = end - !inputLength
        read = len - !outputLength
        if (res < 0) {
          val reason =
            Option(gzip.coursier_gzip_error(stream)).fold("unknown error")(fromCString(_))
          throw new ZipException(s"Corrupt gzip stream ($reason)")
        }
        else if (res > 0) {
          if (!nextMember()) release()
        }
        else if (!hasInput && read == 0)
          throw new EOFException("Unexpected end of ZLIB input stream")
      }
      if (read == 0) -1 else read
    }
  }

  override def close(): Unit = {
    release()
    is.close()
  }
}

private[coursier] object GzipReader {
  private def magic1 = 0x1f
  private def magic2 = 0x8b

  /** See `src/main/c/coursier_gzip.c` */
  @extern
  private trait Gzip {
    def coursier_gzip_new(): Ptr[Byte]                  = extern
    def coursier_gzip_free(stream: Ptr[Byte]): Unit     = extern
    def coursier_gzip_reset(stream: Ptr[Byte]): Unit    = extern
    def coursier_gzip_error(stream: Ptr[Byte]): CString = extern
    def coursier_gzip_inflate(
      stream: Ptr[Byte],
      input: Ptr[Byte],
      inputLength: Ptr[CInt],
      output: Ptr[Byte],
      outputLength: Ptr[CInt]
    ): CInt = extern
  }

  @define("COURSIER_GZIP")
  @link("z")
  @extern
  private object DefaultGzip extends Gzip

  // Like the java.util.zip of Scala Native, leave it to users to link zlib there, whose name varies
  @define("COURSIER_GZIP")
  @extern
  private object WindowsGzip extends Gzip

  private def gzip: Gzip =
    if (isWindows) WindowsGzip
    else DefaultGzip
}
