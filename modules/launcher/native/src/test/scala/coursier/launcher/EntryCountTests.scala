package coursier.launcher

import java.io.ByteArrayOutputStream
import java.util.jar.{Attributes, Manifest}
import java.util.zip.{ZipEntry, ZipOutputStream}

import coursier.launcher.internal.PlatformLauncher
import utest._

object EntryCountTests extends TestSuite {

  // Not with the actual limit: the ZipOutputStream of Scala Native gets very slow with many entries
  private def check(zos: ZipOutputStream, accepted: Int): Unit = {
    for (i <- 1 to accepted) {
      zos.putNextEntry(new ZipEntry(s"e$i"))
      zos.closeEntry()
    }
    assertThrows[UnsupportedOperationException] {
      zos.putNextEntry(new ZipEntry("other"))
    }
    zos.close()
  }

  val tests = Tests {
    test("zip") {
      check(PlatformLauncher.zipOutputStream(new ByteArrayOutputStream, 3, 1000L), 3)
    }
    test("jar") {
      val manifest = new Manifest
      manifest.getMainAttributes.put(Attributes.Name.MANIFEST_VERSION, "1.0")
      // the manifest is an entry too
      check(PlatformLauncher.jarOutputStream(new ByteArrayOutputStream, manifest, 3, 1000L), 2)
    }
    test("size") {
      def write(maxSize: Long): Int = {
        val baos = new ByteArrayOutputStream
        val zos  = PlatformLauncher.zipOutputStream(baos, 3, maxSize)
        zos.putNextEntry(new ZipEntry("a"))
        zos.write(new Array[Byte](1000))
        zos.closeEntry()
        zos.close()
        baos.size()
      }
      val size = write(1000L)
      assert(write(size) == size)
      // only exceeded when writing the end of the central directory
      assertThrows[UnsupportedOperationException](write(size - 1))
      assertThrows[UnsupportedOperationException](write(10L))
    }
  }
}
