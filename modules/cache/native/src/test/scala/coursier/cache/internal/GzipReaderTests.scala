package coursier.cache.internal

import utest._

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}
import java.nio.charset.StandardCharsets
import java.util.zip.{CRC32, GZIPOutputStream, ZipException}

import scala.util.Using

object GzipReaderTests extends TestSuite {

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private def gzip(content: Array[Byte]): Array[Byte] = {
    val baos = new ByteArrayOutputStream
    Using.resource(new GZIPOutputStream(baos))(_.write(content))
    baos.toByteArray
  }

  private def gunzip(content: Array[Byte], bufferSize: Int = 1024): Array[Byte] =
    new GzipReader(new ByteArrayInputStream(content), bufferSize).readAllBytes()

  val tests = Tests {
    val a = Array.tabulate[Byte](200000)(n => (n * n / 7).toByte)
    val b = utf8("something else")

    test("several members") {
      assert(gunzip(gzip(a)).sameElements(a))
      assert(gunzip(gzip(a) ++ gzip(b) ++ gzip(Array.emptyByteArray)).sameElements(a ++ b))
    }
    // the start of a member can be split between two reads
    test("small buffers") {
      val content = gzip(b) ++ gzip(b) ++ gzip(b)
      for (size <- 1 to 40)
        assert(gunzip(content, size).sameElements(b ++ b ++ b))
    }
    test("many members split between reads") {
      val member = gzip(b)
      val count  = 2000
      // each read ends after the first byte of a member
      val is = new ByteArrayInputStream(Array.fill(count)(member).flatten) {
        override def read(buf: Array[Byte], off: Int, len: Int): Int =
          super.read(buf, off, math.min(len, member.length - pos % member.length + 1))
      }
      val res = new GzipReader(is, 64 * 1024).readAllBytes()
      assert(res.sameElements(Array.fill(count)(b).flatten))
    }
    test("small reads") {
      val is  = new GzipReader(new ByteArrayInputStream(gzip(a)), 1024 * 1024)
      val res = Iterator.continually(is.read()).takeWhile(_ >= 0).map(_.toByte).toArray
      assert(res.sameElements(a))
    }
    test("header checksum") {
      val header = gzip(b).take(10).updated(3, 2.toByte) // FHCRC
      val crc    = new CRC32
      crc.update(header)
      val checksum = Array(crc.getValue.toByte, (crc.getValue >> 8).toByte)
      val rest     = gzip(b).drop(10)
      assert(gunzip(header ++ checksum ++ rest).sameElements(b))
      checksum(0) = (checksum(0) ^ 1).toByte
      assertThrows[ZipException](gunzip(header ++ checksum ++ rest))
    }
    test("trailing content ignored") {
      assert(gunzip(gzip(b) ++ new Array[Byte](1000)).sameElements(b))
    }
    test("corrupted") {
      val compressed = gzip(a)
      for (length <- Seq(0, 1, 9, 100, compressed.length - 9, compressed.length - 1))
        assertThrows[IOException](gunzip(compressed.take(length)))
      // content that can be decompressed nonetheless (first byte of a stored block), CRC, then size
      val random = new Array[Byte](1000)
      new java.util.Random(1234L).nextBytes(random)
      val stored = gzip(random)
      assertThrows[IOException](gunzip(stored.updated(500, (stored(500) ^ 1).toByte)))
      for (idx <- Seq(compressed.length - 8, compressed.length - 1))
        assertThrows[IOException] {
          gunzip(compressed.updated(idx, (compressed(idx) ^ 1).toByte))
        }
      assertThrows[IOException](gunzip(a))
    }
  }
}
