package coursier.cache.internal

import java.io.{ByteArrayOutputStream, IOException}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.{CRC32, ZipEntry, ZipException, ZipOutputStream}

import coursier.cache.internal.zip.ZipFile
import utest._

import scala.jdk.CollectionConverters._

object ZipFileTests extends TestSuite {

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private def withZip[T](content: Array[Byte])(f: ZipFile => T): T = {
    val file = Files.createTempFile("zip-file-tests", ".zip")
    try {
      Files.write(file, content)
      val zf = new ZipFile(file.toFile)
      try f(zf)
      finally zf.close()
    }
    finally Files.deleteIfExists(file)
  }

  private def zip(entries: (String, String)*): Array[Byte] = {
    val baos = new ByteArrayOutputStream
    val zos  = new ZipOutputStream(baos)
    for ((name, content) <- entries) {
      val ent = new ZipEntry(name)
      if (name.startsWith("stored")) {
        val crc = new CRC32
        crc.update(utf8(content))
        ent.setMethod(ZipEntry.STORED)
        ent.setSize(utf8(content).length)
        ent.setCrc(crc.getValue)
      }
      zos.putNextEntry(ent)
      zos.write(utf8(content))
      zos.closeEntry()
    }
    zos.close()
    baos.toByteArray
  }

  private def read(zf: ZipFile, name: String): String =
    new String(zf.getInputStream(zf.getEntry(name)).readAllBytes(), StandardCharsets.UTF_8)

  val tests = Tests {
    val content = zip("a.txt" -> "a" * 1000, "dir/" -> "", "stored.txt" -> "stored", "é" -> "e")

    def check(content: Array[Byte]): Unit =
      withZip(content) { zf =>
        val names = zf.entries().asScala.map(_.getName).toList
        assert(names == List("a.txt", "dir/", "stored.txt", "é"))
        assert(read(zf, "a.txt") == "a" * 1000)
        assert(read(zf, "stored.txt") == "stored")
        assert(read(zf, "é") == "e")
        assert(zf.getEntry("dir").getName == "dir/")
        assert(zf.getEntry("nope") == null)
        assert(zf.getEntry("a.txt").getSize == 1000L)
      }

    test("simple") {
      check(content)
    }
    test("preamble") {
      check(utf8("#!/usr/bin/env sh\nexit 0\n") ++ content)
    }
    test("methods") {
      withZip(content) { zf =>
        assert(zf.getEntry("stored.txt").getMethod == ZipEntry.STORED)
        assert(zf.getEntry("a.txt").getMethod == ZipEntry.DEFLATED)
      }
    }
    test("entries with the same name") {
      // same length, so that names can be changed in the archive
      val zip0 = zip("foo1" -> "first", "foo2" -> "second", "other" -> "")
      val zip1 = new String(zip0, StandardCharsets.ISO_8859_1)
        .replace("foo2", "foo1")
        .getBytes(StandardCharsets.ISO_8859_1)
      withZip(zip1) { zf =>
        val entries = zf.entries().asScala.toList
        assert(entries.map(_.getName) == List("foo1", "foo1", "other"))
        val contents = entries.map { ent =>
          new String(zf.getInputStream(ent).readAllBytes(), StandardCharsets.UTF_8)
        }
        assert(contents == List("first", "second", ""))
        assert(read(zf, "foo1") == "second")
      }
    }
    test("any order") {
      withZip(content) { zf =>
        for (_ <- 1 to 2) {
          assert(read(zf, "é") == "e")
          assert(read(zf, "a.txt") == "a" * 1000)
          assert(read(zf, "stored.txt") == "stored")
          // not fully read
          val is = zf.getInputStream(zf.getEntry("a.txt"))
          assert(is.read() == 'a')
          is.close()
        }
      }
    }
    test("corrupted") {
      // content of the stored entry, that comes after its name
      val idx = content.indexOfSlice(utf8("stored.txt")) + "stored.txt".length
      assert(content(idx) == 's')
      withZip(content.updated(idx, 'S'.toByte)) { zf =>
        for (_ <- 1 to 2)
          assertThrows[ZipException](read(zf, "stored.txt"))
        // other entries can still be read
        assert(read(zf, "a.txt") == "a" * 1000)
        assert(read(zf, "é") == "e")
      }
      // truncated
      assertThrows[ZipException](withZip(content.take(content.length - 30))(_ => ()))
    }
    test("unreadable files aren't invalid archives") {
      if (!scala.util.Properties.isWin) {
        val file = Files.createTempFile("zip-file-tests", ".zip")
        try {
          Files.write(file, content)
          Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("-w-------"))
          // root can read it
          if (!Files.isReadable(file)) {
            val ex = assertThrows[IOException](new ZipFile(file.toFile))
            assert(!ex.isInstanceOf[ZipException])
          }
        }
        finally Files.deleteIfExists(file)
      }
    }
    test("interleaved reads") {
      withZip(content) { zf =>
        val a   = zf.getInputStream(zf.getEntry("stored.txt"))
        val b   = zf.getInputStream(zf.getEntry("stored.txt"))
        val res = Iterator.continually((a.read(), b.read())).takeWhile(_._1 >= 0).toList
        assert(res == utf8("stored").toList.map(c => (c.toInt, c.toInt)))
      }
    }
    test("empty") {
      withZip(utf8("PK\u0005\u0006") ++ new Array[Byte](18)) { zf =>
        assert(!zf.entries().hasMoreElements)
      }
    }
    test("empty with a comment") {
      withZip(utf8("PK\u0005\u0006") ++ new Array[Byte](16) ++ utf8("\u0003\u0000foo")) { zf =>
        assert(!zf.entries().hasMoreElements)
      }
    }
    test("size of symbolic links") {
      val entry = ArchiveEntry("link", ArchiveEntry.SymbolicLink("é.txt"), Some(0L), None, None)
      assert(ZipFile.zipEntry(entry, stored = true, None).getSize == 6L)
    }
    test("not a zip file") {
      assertThrows[ZipException](withZip(utf8("something else " * 10))(_ => ()))
      assertThrows[ZipException](withZip(Array.emptyByteArray)(_ => ()))
    }
  }
}
