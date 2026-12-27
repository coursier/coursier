package coursier.cache.internal

import coursier.cache.{ArchiveType, TestArchives, TestEntry, TestUtil, UnArchiver}
import utest._

import java.nio.charset.StandardCharsets

import scala.util.{Properties, Try}

object ArchiveReadersTests extends TestSuite {

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  private def padded(content: Array[Byte]): Array[Byte] =
    content.padTo((content.length + 511) / 512 * 512, 0.toByte)

  // tar header and content
  private def tarEntry(name: String, typeFlag: Char, content: Array[Byte]): Array[Byte] =
    TestArchives.tarHeader(utf8(name), typeFlag, content.length) ++ padded(content)

  private def paxRecord(key: String, value: String): Array[Byte] = {
    val suffix = utf8(s" $key=$value\n")
    val length = Iterator.from(suffix.length).find(n => n == n.toString.length + suffix.length).get
    utf8(length.toString) ++ suffix
  }

  private def extract[T](tpe: ArchiveType, content: Array[Byte])(f: os.Path => T): T =
    TestUtil.withTmpDir { dir =>
      val archive = dir / "archive"
      os.write(archive, content)
      UnArchiver.default().extract(tpe, archive.toIO, (dir / "dest").toIO, overwrite = false)
      f(dir / "dest")
    }

  private def checkFails(tpe: ArchiveType, content: Array[Byte], message: String): Unit = {
    val error = Try(extract(tpe, content)(_ => ())).failed.get.getMessage
    assert(error.contains(message))
  }

  private val longName = ("directory-" * 9 + "/") * 3 + "é"

  val tests = Tests {

    test("tar") {
      test("GNU long names") {
        val content = tarEntry("././@LongLink", 'L', utf8(longName + "\u0000")) ++
          tarEntry(longName.take(100), '0', utf8("content")) ++
          TestArchives.tarEnd
        extract(ArchiveType.Tar, content) { dest =>
          assert(os.read(dest / os.RelPath(longName)) == "content")
        }
      }
      test("pax attributes") {
        val attributes = paxRecord("path", longName) ++
          paxRecord("size", "7") ++
          paxRecord("mtime", "1500000000.25")
        val content = tarEntry("PaxHeaders/file", 'x', attributes) ++
          // the pax size wins over that one
          TestArchives.tarHeader(utf8("file"), '0', 0L) ++ padded(utf8("content")) ++
          tarEntry("other", '0', utf8("other")) ++
          TestArchives.tarEnd
        extract(ArchiveType.Tar, content) { dest =>
          val file = dest / os.RelPath(longName)
          assert(os.read(file) == "content")
          assert(os.mtime(file) / 1000L == 1500000000L)
          assert(os.read(dest / "other") == "other")
        }
      }
      test("binary size") {
        val size = Array[Byte](0x80.toByte, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 7)
        val content =
          TestArchives.tarHeader(utf8("file"), '0', 0L, rawSize = Some(size)) ++
            padded(utf8("content")) ++
            TestArchives.tarEnd
        extract(ArchiveType.Tar, content) { dest =>
          assert(os.read(dest / "file") == "content")
        }
      }
      test("no permissions") {
        if (!Properties.isWin) {
          val content = TestArchives.tarHeader(utf8("file"), '0', 0L, mode = 0) ++
            TestArchives.tarEnd
          extract(ArchiveType.Tar, content) { dest =>
            assert(os.perms(dest / "file").value == 0)
          }
        }
      }
      test("hard links") {
        def content(target: String) = tarEntry("dir/file", '0', utf8("content")) ++
          TestArchives.tarHeader(utf8("link"), '1', 0L, linkName = utf8(target)) ++
          TestArchives.tarEnd
        extract(ArchiveType.Tar, content("dir/file")) { dest =>
          assert(os.read(dest / "link") == "content")
        }
        checkFails(ArchiveType.Tar, content("dir/nope"), "Hard link")
        checkFails(ArchiveType.Tar, content("../archive"), "outside of the target directory")
      }
      test("hard link to symbolic link") {
        if (!Properties.isWin) {
          val content = tarEntry("file", '0', utf8("content")) ++
            TestArchives.tarHeader(utf8("s"), '2', 0L, linkName = utf8("file")) ++
            TestArchives.tarHeader(utf8("link"), '1', 0L, linkName = utf8("s")) ++
            TestArchives.tarEnd
          checkFails(ArchiveType.Tar, content, "Hard link")
        }
      }
      test("files don't go through existing links") {
        if (!Properties.isWin) {
          val content = tarEntry("file", '0', utf8("content")) ++
            TestArchives.tarHeader(utf8("s"), '2', 0L, linkName = utf8("file")) ++
            tarEntry("s", '0', utf8("overwritten")) ++
            TestArchives.tarEnd
          extract(ArchiveType.Tar, content) { dest =>
            assert(os.read(dest / "file") == "content")
          }
        }
      }
      test("unsupported or invalid") {
        val valid = tarEntry("file", '0', utf8("content"))
        checkFails(ArchiveType.Tar, valid.take(600), "Truncated")
        checkFails(ArchiveType.Tar, valid.take(300), "Unrecognized archive format")
        checkFails(ArchiveType.Tar, valid.updated(0, 'F'.toByte), "Unrecognized archive format")
        checkFails(ArchiveType.Tar, tarEntry("dev", '3', Array.emptyByteArray), "device")
        checkFails(
          ArchiveType.Tar,
          TestArchives.tarHeader(utf8("name"), 'L', 1L << 32),
          "Truncated"
        )
        checkFails(ArchiveType.Tar, tarEntry("h", 'x', utf8("999 path=a\n")), "Damaged tar")
        checkFails(ArchiveType.Tar, tarEntry("h", 'x', utf8("0 path=a\n")), "Damaged tar")
      }
      test("unsupported compressions") {
        for (tpe <- Seq(ArchiveType.Tbz2, ArchiveType.Txz, ArchiveType.Tzst))
          checkFails(tpe, utf8("content"), "not supported by this launcher")
      }
    }

    test("zip") {
      val entries = Seq(TestEntry("dir/file", "content"), TestEntry("other", "other"))
      test("preamble") {
        // like coursier launchers
        extract(ArchiveType.Zip, utf8("#!/bin/sh\nexit 1\n") ++ TestArchives.zip(entries)) { dest =>
          assert(os.read(dest / "dir" / "file") == "content")
          assert(os.read(dest / "other") == "other")
        }
      }
      test("entries outside of the archive") {
        for (name <- Seq("../escaped", "/escaped", "dir/../../escaped"))
          checkFails(
            ArchiveType.Zip,
            TestArchives.zip(Seq(TestEntry(name, "content"))),
            "outside of the target directory"
          )
      }
      test("invalid") {
        val valid = TestArchives.zip(entries)
        checkFails(ArchiveType.Zip, valid.take(valid.length - 30), "Cannot read zip archive")
        checkFails(ArchiveType.Zip, valid.drop(10), "Cannot read zip archive")
        // CRC in the central directory, that differs from the one next to the entry then
        val idx = valid.indexOfSlice(Seq[Byte](0x50, 0x4b, 1, 2)) + 16
        checkFails(ArchiveType.Zip, valid.updated(idx, (valid(idx) ^ 1).toByte), "CRC32")
      }
    }

    test("ar") {
      val magic = utf8("!<arch>\n")
      test("GNU names") {
        val names = utf8("some-quite-long-name/\nother-quite-long-names/\n")
        val content = magic ++
          TestArchives.arHeader("//", names.length) ++ names ++
          TestArchives.arHeader("/22", 3) ++ utf8("abc\n") ++
          TestArchives.arHeader("short/", 1) ++ utf8("d\n")
        assert(names.length % 2 == 0)
        extract(ArchiveType.Ar, content) { dest =>
          assert(os.read(dest / "other-quite-long-names") == "abc")
          assert(os.read(dest / "short") == "d")
        }
      }
      test("BSD names") {
        val content = magic ++
          TestArchives.arHeader(
            "#1/20",
            23
          ) ++ utf8("some-long-name\u0000\u0000\u0000\u0000\u0000\u0000") ++
          utf8("abc\n")
        extract(ArchiveType.Ar, content) { dest =>
          assert(os.read(dest / "some-long-name") == "abc")
        }
      }
      test("invalid") {
        checkFails(ArchiveType.Ar, utf8("not an archive"), "Unrecognized archive format")
        checkFails(ArchiveType.Ar, magic ++ TestArchives.arHeader("a", 4), "Truncated")
        checkFails(
          ArchiveType.Ar,
          magic ++ TestArchives.arHeader("/12", 4) ++ utf8("abcd"),
          "Can't find long filename"
        )
      }
    }
  }
}
