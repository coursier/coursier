package coursier.cache.internal

import java.io.{ByteArrayInputStream, IOException, InputStream}
import java.util.Random

import coursier.cache.{ArchiveType, NativeCompressors}
import utest._

object DecompressorStreamTests extends TestSuite {

  private final case class Format(
    name: String,
    archiveType: ArchiveType.Tar,
    compress: Array[Byte] => Array[Byte]
  )

  private val formats = Seq(
    Format("bzip2", ArchiveType.Tbz2, NativeCompressors.bzip2),
    Format("xz", ArchiveType.Txz, NativeCompressors.xz),
    Format("zstd", ArchiveType.Tzst, NativeCompressors.zstd)
  )

  // larger than the buffers, half of it not compressible
  private lazy val content: Array[Byte] = {
    val random = new Array[Byte](300 * 1024)
    new Random(1234L).nextBytes(random)
    random ++ Array.fill(300 * 1024)('a'.toByte)
  }

  // returns fewer bytes than asked for
  private class SlowInputStream(bytes: Array[Byte], max: Int) extends ByteArrayInputStream(bytes) {
    var closeCount = 0
    override def read(b: Array[Byte], off: Int, len: Int): Int =
      super.read(b, off, math.min(len, max))
    override def close(): Unit =
      closeCount += 1
  }

  private def open(format: Format, is: InputStream): InputStream =
    PlatformUnArchiver.decompressTar(format.archiveType, is)

  private def decompress(format: Format, bytes: Array[Byte]): Array[Byte] = {
    val is = open(format, new ByteArrayInputStream(bytes))
    try FileUtil.readFully(is)
    finally is.close()
  }

  private def check(actual: Array[Byte], expected: Array[Byte]): Unit = {
    val same = java.util.Arrays.equals(actual, expected)
    assert(same)
  }

  val tests = Tests {
    test("empty reads") {
      // nothing is read from the input
      for (format <- formats) {
        val is = open(format, new ByteArrayInputStream(Array.emptyByteArray))
        assert(is.read(new Array[Byte](0), 0, 0) == 0)
        assertThrows[IndexOutOfBoundsException](is.read(new Array[Byte](1), 1, 1))
        is.close()
      }
    }
    test("content") {
      for (format <- formats; content0 <- Seq(content, Array[Byte](1), Array.emptyByteArray))
        check(decompress(format, format.compress(content0)), content0)
    }

    test("small reads") {
      val content0 = content.takeRight(300 * 1024 + 2000)
      for (format <- formats) {
        val is  = open(format, new SlowInputStream(format.compress(content0), 7))
        val res = Iterator.continually(is.read()).takeWhile(_ >= 0).map(_.toByte).toArray
        check(res, content0)
        val afterEnd = is.read()
        assert(afterEnd == -1)
        is.close()
      }
    }

    test("concatenated") {
      for (format <- formats) {
        val bytes = format.compress(content) ++ format.compress(Array[Byte](1, 2, 3))
        check(decompress(format, bytes), content ++ Array[Byte](1, 2, 3))
      }
    }

    test("truncated") {
      for (format <- formats) {
        val bytes = format.compress(content)
        for (length <- Seq(0, 1, 3, 9, 10, 100, bytes.length / 2, bytes.length - 1))
          assertThrows[IOException] {
            decompress(format, bytes.take(length))
          }
      }
    }

    test("corrupt") {
      for (format <- formats) {
        val ex = assertThrows[IOException] {
          decompress(format, "not compressed at all".getBytes("UTF-8"))
        }
        assert(ex.getMessage.startsWith(s"Invalid ${format.name} data"))

        // the zstd frames written here have no checksum
        if (format.name != "zstd") {
          val bytes = format.compress(content)
          val idx   = bytes.length / 2
          bytes(idx) = (bytes(idx) ^ 0x55).toByte
          assertThrows[IOException] {
            decompress(format, bytes)
          }
        }
      }
    }

    test("close") {
      for (format <- formats) {
        val underlying = new SlowInputStream(format.compress(content), 1000)
        val is         = open(format, underlying)
        val buf        = new Array[Byte](10)
        assert(is.read(buf) > 0)
        is.close()
        is.close()
        val closeCount = underlying.closeCount
        assert(closeCount == 1)
        assertThrows[IOException] {
          is.read(buf)
        }
        // never read
        open(format, new SlowInputStream(Array.emptyByteArray, 1)).close()
      }
    }
  }
}
