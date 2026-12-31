package coursier.cache.internal

import java.io.{EOFException, IOException, InputStream, PushbackInputStream}

/** Decompresses a stream with libarchive
  *
  * Successive compressed streams are all read.
  */
private[internal] final class DecompressorStream(is: InputStream, filter: ArchiveReader.Filter)
    extends InputStream {

  private var reader  = Option.empty[ArchiveReader]
  private var content = Option.empty[InputStream]
  private var closed  = false

  // Once told what the compression is, libarchive sees some of the invalid inputs as having no
  // content, rather than failing
  private def open(): InputStream = {
    val start = is.readNBytes(filter.startLength)
    if (start.length < filter.startLength)
      throw new EOFException(s"Truncated ${filter.name} data")
    if (!filter.isValidStart(start))
      throw filter.error("unrecognized header")
    val is0 = new PushbackInputStream(is, start.length)
    is0.unread(start)
    val reader0 = ArchiveReader.decompress(filter, is0)
    reader = Some(reader0)
    // no entry if there's no content
    reader0.next().map(_.kind) match {
      case Some(ArchiveEntry.RegularFile(content)) => content()
      case _                                       => InputStream.nullInputStream()
    }
  }

  override def read(b: Array[Byte], off: Int, len: Int): Int = {
    if (closed)
      throw new IOException("Stream closed")
    if (off < 0 || len < 0 || len > b.length - off)
      throw new IndexOutOfBoundsException
    if (len == 0) 0
    else {
      val content0 = content.getOrElse {
        val content1 = open()
        content = Some(content1)
        content1
      }
      content0.read(b, off, len)
    }
  }

  private val singleByte = new Array[Byte](1)
  def read(): Int =
    if (read(singleByte, 0, 1) < 0) -1
    else singleByte(0) & 0xff

  override def close(): Unit =
    if (!closed) {
      closed = true
      reader.foreach(_.close())
      is.close()
    }
}
