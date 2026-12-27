package coursier.cache

import java.io.{ByteArrayOutputStream, OutputStream}
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets
import java.util.zip.{CRC32, Deflater, DeflaterOutputStream}

/** Writes archives, without the Java libraries that the tests use on the JVM */
object TestArchives {

  def supportsAllCompressions = false

  def bzip2: Option[Array[Byte] => Array[Byte]] = None
  def zstd: Option[Array[Byte] => Array[Byte]]  = None
  def xz: Option[Array[Byte] => Array[Byte]]    = None

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private def writePadded(os: OutputStream, content: Array[Byte], blockSize: Int): Unit = {
    os.write(content)
    os.write(new Array[Byte]((blockSize - content.length % blockSize) % blockSize))
  }

  def tarHeader(
    name: Array[Byte],
    typeFlag: Char,
    size: Long,
    mode: Int = 0x1a4, // 0644
    linkName: Array[Byte] = Array.emptyByteArray,
    rawSize: Option[Array[Byte]] = None
  ): Array[Byte] = {
    val header = new Array[Byte](512)
    def set(offset: Int, bytes: Array[Byte]): Unit =
      System.arraycopy(bytes, 0, header, offset, bytes.length)
    def octal(value: Long, length: Int): Array[Byte] =
      utf8(("0" * length + value.toOctalString).takeRight(length))
    set(0, name.take(100))
    set(100, octal(mode, 7))
    set(108, octal(0, 7))
    set(116, octal(0, 7))
    set(124, rawSize.getOrElse(octal(size, 11)))
    set(136, octal(1000000000L, 11))
    set(148, utf8("        "))
    header(156) = typeFlag.toByte
    set(157, linkName.take(100))
    set(257, utf8("ustar\u000000"))
    set(148, octal(header.map(_ & 0xff).sum.toLong, 6))
    header(154) = 0
    header
  }

  def tarEnd: Array[Byte] = new Array[Byte](1024)

  def tar(entries: Seq[TestEntry]): Array[Byte] = {
    val os = new ByteArrayOutputStream
    for (e <- entries)
      if (e.isSymbolicLink)
        os.write(tarHeader(utf8(e.name), '2', 0L, linkName = e.content))
      else {
        os.write(tarHeader(utf8(e.name), '0', e.content.length, e.mode.getOrElse(0x1a4)))
        writePadded(os, e.content, 512)
      }
    writePadded(os, tarEnd, 10240)
    os.toByteArray
  }

  def zip(entries: Seq[TestEntry]): Array[Byte] = {
    val os         = new ByteArrayOutputStream
    val centralDir = new ByteArrayOutputStream
    for (e <- entries) {
      val offset   = os.size()
      val name     = utf8(e.name)
      val deflated = new ByteArrayOutputStream
      val dos      = new DeflaterOutputStream(deflated, new Deflater(-1, true))
      dos.write(e.content)
      dos.close()
      val crc = new CRC32
      crc.update(e.content)

      // the fields that local and central headers have in common
      def common(buf: ByteBuffer): ByteBuffer =
        buf
          .putShort(20)                                 // version needed
          .putShort(0x0800)                             // flags: names in UTF-8
          .putShort(8)                                  // deflate
          .putShort(0)                                  // time
          .putShort(((41 << 9) | (1 << 5) | 1).toShort) // date
          .putInt(crc.getValue().toInt)
          .putInt(deflated.size())
          .putInt(e.content.length)
          .putShort(name.length.toShort)
          .putShort(0) // extra field length

      val local = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
      common(local.putInt(0x04034b50))
      os.write(local.array())
      os.write(name)
      os.write(deflated.toByteArray)

      val mode    = if (e.isSymbolicLink) Some(0xa1ff) else e.mode // S_IFLNK | 0777
      val central = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
      common(central.putInt(0x02014b50).putShort((if (mode.isEmpty) 20 else (3 << 8) | 20).toShort))
        .putShort(0) // comment length
        .putShort(0) // disk number
        .putShort(0) // internal attributes
        .putInt(mode.getOrElse(0) << 16)
        .putInt(offset)
      centralDir.write(central.array())
      centralDir.write(name)
    }
    val end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
    end
      .putInt(0x06054b50)
      .putInt(0) // disk numbers
      .putShort(entries.length.toShort)
      .putShort(entries.length.toShort)
      .putInt(centralDir.size())
      .putInt(os.size())
    os.write(centralDir.toByteArray)
    os.write(end.array())
    os.toByteArray
  }

  def arHeader(name: String, size: Long): Array[Byte] =
    utf8(name.padTo(16, ' ') + "1000000000  0     0     100644  " +
      size.toString.padTo(10, ' ') + "`\n")

  def ar(entries: Seq[TestEntry]): Array[Byte] = {
    val os = new ByteArrayOutputStream
    os.write(utf8("!<arch>\n"))
    for (e <- entries) {
      os.write(arHeader(e.name, e.content.length))
      writePadded(os, e.content, 2)
    }
    os.toByteArray
  }
}
