package coursier.cache.internal

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

import utest._

object ArchiveIntegrityTests extends TestSuite {

  private def gzip(content: Array[Byte]): Array[Byte] = {
    val baos = new ByteArrayOutputStream
    val gzos = new GZIPOutputStream(baos)
    gzos.write(content)
    gzos.close()
    baos.toByteArray
  }

  private def check(content: Array[Byte]): Option[Boolean] = {
    val file = Files.createTempFile("integrity", ".gz")
    try {
      Files.write(file, content)
      ArchiveIntegrity.check("https://example.com/file.gz", file.toFile)
    }
    finally Files.deleteIfExists(file)
  }

  val tests = Tests {
    test("gzip") {
      val valid = gzip(Array.tabulate[Byte](100000)(n => (n * n / 7).toByte))
      test("valid") {
        assert(check(valid) == Some(true))
      }
      test("truncated") {
        // in the compressed content, then in what follows it (CRC and size)
        for (missing <- Seq(valid.length / 2, 100, 8, 7, 4, 1)) {
          val res = check(valid.dropRight(missing))
          assert(res == Some(false))
        }
      }
      test("invalid CRC") {
        val idx = valid.length - 8
        val res = check(valid.updated(idx, (valid(idx) ^ 1).toByte))
        assert(res == Some(false))
      }
    }
  }
}
