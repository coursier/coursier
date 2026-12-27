package coursier.cache

import coursier.cache.TestUtil._
import coursier.cache.internal.PlatformUnArchiver.ArchiverException
import coursier.core.Authentication
import coursier.util.{Artifact, Task}
import utest._

import java.io.{ByteArrayOutputStream, File}
import java.nio.charset.StandardCharsets
import java.util.zip.{GZIPOutputStream, ZipEntry, ZipOutputStream}

import scala.concurrent.Await
import scala.concurrent.duration.Duration
import scala.util.{Properties, Try, Using}

abstract class ArchiveCacheTests extends TestSuite {

  def sandboxedCache = coursier.cache.FileCache[Task]((os.pwd / "test-cache").toIO)
  def archiveCache(location: os.Path): ArchiveCache[Task] =
    ArchiveCache.create[Task](location.toIO)
  // Uncomment this to re-download everything in a test run
  // .withCache(sandboxedCache)

  def notOnWindows: Boolean = false

  def checkArchiveHas(archiveUrl: String, pathInArchive: os.SubPath): Unit =
    checkArchiveHas(Artifact(archiveUrl), pathInArchive)

  def checkArchiveHas(
    archiveUrl: String,
    pathInArchiveOpt: Option[os.SubPath] = None,
    withFileOpt: Option[File => Unit] = None
  ): Unit =
    checkArchiveHas(Artifact(archiveUrl), pathInArchiveOpt, None)

  def checkArchiveHas(archive: Artifact, pathInArchive: os.SubPath): Unit =
    checkArchiveHas(archive, Some(pathInArchive), None)

  def checkArchiveHas(
    archive: Artifact,
    pathInArchiveOpt: Option[os.SubPath],
    withFileOpt: Option[File => Unit]
  ): Unit =
    withTmpDir { dir =>
      val archiveCache0 = archiveCache(dir / "arc")

      val future = archiveCache0
        .get(archive)
        .future()(archiveCache0.cache.ec)
      val archiveDir = Await.result(future, Duration.Inf).toTry.get
      pathInArchiveOpt match {
        case None => archiveDir
        case Some(pathInArchive) =>
          val file = new File(archiveDir, pathInArchive.toString)
          assert(file.exists())
          assert(file.isFile())
          for (withFile <- withFileOpt)
            withFile(file)
      }
    }

  private def defaultCache() =
    Cache.default match {
      case fc: FileCache[Task] => fc
      case other =>
        sys.error(s"Expected default cache to be a FileCache, got $other")
    }

  def actualTests = Tests {
    test("jar") {
      checkArchiveHas(
        "https://repo1.maven.org/maven2/org/fusesource/jansi/jansi/2.4.1/jansi-2.4.1.jar",
        os.sub / "org/fusesource/jansi/internal/native/Mac/arm64/libjansi.jnilib"
      )
    }

    test("txz") {
      if (TestArchives.supportsAllCompressions) checkArchiveHas(
        "https://ftp.gnu.org/gnu/hello/hello-2.7.tar.xz",
        os.sub / "hello-2.7/src/hello.c"
      )
    }

    test("zst") {
      if (TestArchives.supportsAllCompressions) checkArchiveHas(
        "https://archive.archlinux.org/packages/b/busybox/busybox-1.36.1-2-x86_64.pkg.tar.zst",
        os.sub / "usr/bin/busybox"
      )
    }

    test("deb") {
      checkArchiveHas(
        "https://github.com/VirtusLab/scala-cli/releases/download/v1.7.1/scala-cli-x86_64-pc-linux.deb",
        os.sub / "control.tar.zst"
      )
    }

    test("xz") {
      if (TestArchives.supportsAllCompressions) checkArchiveHas(
        "https://github.com/xz-mirror/xz/raw/refs/heads/master/tests/files/good-1-check-sha256.xz",
        os.sub
      )
    }

    test("aar") {
      checkArchiveHas(
        "https://maven.google.com/com/android/support/support-fragment/25.3.1/support-fragment-25.3.1.aar",
        os.sub / "classes.jar"
      )
    }

    test("jar-in-aar") {
      test {
        checkArchiveHas(
          "https://maven.google.com/com/android/support/support-fragment/25.3.1/support-fragment-25.3.1.aar!classes.jar!android/support/v4/app/ListFragment.class"
        )
      }

      test {
        checkArchiveHas(
          "https://maven.google.com/com/android/support/support-fragment/25.3.1/support-fragment-25.3.1.aar!classes.jar!",
          os.sub / "android/support/v4/app/ListFragment.class"
        )
      }
    }

    test("detect tgz") {

      val repoName = "library/hello-world"
      val auth = Authentication.byNameBearerToken(
        DockerTestUtil.token(repoName)
      )

      checkArchiveHas(
        Artifact(
          s"https://registry-1.docker.io/v2/$repoName/blobs/sha256:c9c5fd25a1bdc181cb012bc4fbb1ab272a975728f54064b7ae3ee8e77fd28c46"
        )
          .copy(authentication = Some(auth)),
        os.sub / "hello"
      )
    }

    test("archive in archive") {
      test {
        if (TestArchives.supportsAllCompressions) checkArchiveHas(
          "https://github.com/VirtusLab/scala-cli/releases/download/v1.7.1/scala-cli-x86_64-pc-linux.deb!data.tar.zst!usr/bin/scala-cli"
        )
      }

      test {
        if (TestArchives.supportsAllCompressions) checkArchiveHas(
          "https://github.com/VirtusLab/scala-cli/releases/download/v1.7.1/scala-cli-x86_64-pc-linux.deb!data.tar.zst!",
          os.sub / "usr/bin/scala-cli"
        )
      }

      // TODO Add that back after having factored some Debian index related helpers from QemuFiles,
      // so that we can get from the index the latest URL of the package. Hard-coded addresses tend
      // to disappear after some time.
      // checkArchiveHas(
      //   "https://ftp.debian.org/debian/pool/main/h/hello/hello_2.10-3+b1_arm64.deb!data.tar.xz!usr/share/doc/hello/changelog.gz!",
      //   withFileOpt = Some { changelog =>
      //     val content = os.read(os.Path(changelog))
      //     assert(content.startsWith("2014-11-16  Sami Kerola  <kerolasa@iki.fi>"))
      //   }
      // )
    }

    test("short path dir") {
      val archive =
        Artifact("https://repo1.maven.org/maven2/org/fusesource/jansi/jansi/2.4.1/jansi-2.4.1.jar")
      val pathInArchive = os.sub / "org/fusesource/jansi/internal/native/Mac/arm64/libjansi.jnilib"
      withTmpDir { dir =>
        val defaultDir = dir / "arc"
        val shortBase  = dir / "short"

        def check(useShortBase: Boolean): Unit = {
          val archiveCache0 = archiveCache(defaultDir)
            .copy(shortPathDirectory = if (useShortBase) Some(shortBase.toIO) else None)

          val future = archiveCache0
            .get(archive)
            .future()(archiveCache0.cache.ec)
          val archiveDir = Await.result(future, Duration.Inf).toTry.get
          val file       = new File(archiveDir, pathInArchive.toString)
          assert(file.exists())
          assert(file.isFile())

          if (useShortBase) {
            assert(archiveDir.toPath.startsWith(shortBase.toNIO))
            assert(!archiveDir.toPath.startsWith(defaultDir.toNIO))
          }
          else {
            assert(!archiveDir.toPath.startsWith(shortBase.toNIO))
            assert(archiveDir.toPath.startsWith(defaultDir.toNIO))
          }

          val subPath = os.Path(archiveDir)
            .relativeTo(if (useShortBase) shortBase else defaultDir)
            .asSubPath
          if (useShortBase)
            assert(subPath.segments.length == 1) // checksum should be the only component
          else
            assert(subPath.segments.length > 1)
        }

        check(useShortBase = true)
        check(useShortBase = false)
      }
    }

    def integrityTest(
      artifact: Artifact,
      expectedElems: Seq[os.SubPath],
      truncate: Boolean
    ): Unit =
      withTmpDir { dir =>
        val cache         = defaultCache().copy(location = (dir / "cache").toIO)
        val archiveCache0 = archiveCache(dir / "arc").copy(cache = cache)

        val localArchivePath = cache.file(artifact).run.unsafeRun()(cache.ec) match {
          case Left(err) =>
            throw new Exception(err)
          case Right(f) =>
            os.Path(f)
        }

        val size = os.size(localArchivePath)

        def corrupt(): Unit = {
          val modifiedTime = os.mtime(localArchivePath)
          // corrupt the archive
          val content = os.read.bytes(localArchivePath)
          os.write.over(
            localArchivePath,
            if (truncate)
              content.take(content.length - 200)
            else
              content.take(content.length / 2) ++
                Array.fill[Byte](10)(0) ++
                content.drop(content.length / 2)
          )
          os.mtime.set(localArchivePath, modifiedTime)
          val corruptedSize = os.size(localArchivePath)
          val expectedSize  = if (truncate) size - 200 else size + 10
          assert(corruptedSize == expectedSize)
        }

        corrupt()

        val archiveDir = archiveCache0.get(artifact).unsafeRun()(cache.ec) match {
          case Left(err) =>
            throw new Exception(err)
          case Right(path) =>
            os.Path(path)
        }

        val finalSize = os.size(localArchivePath)
        assert(finalSize == size)

        val integrityFile = localArchivePath / os.up / s".${localArchivePath.last}__integrity"

        // For now, the integrity file doesn't exist after a re-download, as we don't do
        // an integrity check right after a failed one, to avoid going into loops.
        assert(!os.exists(integrityFile))

        if (os.isDir(archiveDir)) {
          import scala.math.Ordering.Implicits._
          val elems = os.walk(archiveDir)
            .filter(os.isFile)
            .map(_.relativeTo(archiveDir).asSubPath)
            // not sure why this ordering isn't the default
            .sortBy(_.segments)
          if (elems != expectedElems)
            pprint.err.log(elems)
          assert(expectedElems == elems)
        }
        else
          Nil

        archiveCache0.get(artifact).unsafeRun()(cache.ec) match {
          case Left(err) =>
            throw new Exception(err)
          case Right(_) =>
        }

        // Integrity check should succeed upon second access, and should write a file for it
        assert(os.exists(integrityFile))

        os.remove.all(archiveDir)

        // Corrupt the archive, but keep the integrity file
        corrupt()

        val failed =
          try {
            archiveCache0.get(artifact).unsafeRun()(cache.ec)
            false
          }
          catch {
            case err: ArchiverException =>
              pprint.err.log(err)
              true
            case err: java.util.zip.ZipException =>
              pprint.err.log(err)
              true
            case err: java.io.EOFException =>
              pprint.err.log(err)
              true
          }
        assert(failed)
      }

    def zipIntegrityTest(truncate: Boolean): Unit =
      integrityTest(
        Artifact(
          "https://repo1.maven.org/maven2/com/lihaoyi/mill-dist/1.0.3/mill-dist-1.0.3-example-androidlib-java-1-hello-world.zip"
        ),
        Seq(
          os.sub / "app/releaseKey.jks",
          os.sub / "app/src/androidTest/java/com/helloworld/app/ExampleInstrumentedTest.java",
          os.sub / "app/src/main/AndroidManifest.xml",
          os.sub / "app/src/main/java/com/helloworld/SampleLogic.java",
          os.sub / "app/src/main/java/com/helloworld/app/MainActivity.java",
          os.sub / "app/src/main/res/values/colors.xml",
          os.sub / "app/src/main/res/values/strings.xml",
          os.sub / "app/src/test/java/com/helloworld/ExampleUnitTest.java",
          os.sub / "build.mill",
          os.sub / "mill",
          os.sub / "mill.bat"
        ).map(os.sub / "mill-dist-1.0.3-example-androidlib-java-1-hello-world" / _),
        truncate = truncate
      )

    def gzipIntegrityTest(truncate: Boolean): Unit =
      integrityTest(
        // random gzip file found on Maven Central
        Artifact(
          "https://repo1.maven.org/maven2/org/danbrough/kotlinxtras/curl/binaries/curlLinuxX64/7_86_0/curlLinuxX64-7_86_0.gz"
        ),
        Nil,
        truncate = truncate
      )

    test("zip integrity") {
      test("corrupt") {
        zipIntegrityTest(truncate = false)
      }
      test("truncate") {
        zipIntegrityTest(truncate = true)
      }
    }

    test("no integrity check on local files outside the cache") {
      withTmpDir { dir =>
        val archiveCache0 = archiveCache(dir / "arc").copy(
          cache = defaultCache().copy(location = (dir / "cache").toIO)
        )
        val localDir = dir / "local"
        def get(file: os.Path) =
          archiveCache0.get(Artifact(file.toNIO.toUri.toASCIIString)).unsafeRun()(
            archiveCache0.cache.ec
          )

        val content = "Hello\n".getBytes(StandardCharsets.UTF_8)
        val baos    = new ByteArrayOutputStream
        Using.resource(new GZIPOutputStream(baos))(_.write(content))
        val gzContent = baos.toByteArray

        val valid = localDir / "valid.gz"
        os.write(valid, gzContent, createFolders = true)
        get(valid) match {
          case Left(err) => throw new Exception(err)
          case Right(f)  => assert(os.read.bytes(os.Path(f)).toSeq == content.toSeq)
        }

        val corrupted = localDir / "corrupted.gz"
        os.write(corrupted, gzContent.take(gzContent.length - 4))
        val res = Try(get(corrupted))
        assert(res.isFailure || res.toOption.exists(_.isLeft))

        // no integrity files written next to local files, and corrupted ones not deleted
        val listing = os.list(localDir).map(_.last).sorted
        assert(listing == Seq("corrupted.gz", "valid.gz"))
      }
    }

    test("sub-paths stay within their archive") {
      withTmpDir { dir =>
        val archiveCache0 = archiveCache(dir / "arc").copy(
          cache = defaultCache().copy(location = (dir / "cache").toIO)
        )
        def get(url: String) =
          archiveCache0.get(Artifact(url)).unsafeRun()(archiveCache0.cache.ec)
        def getIfExists(url: String) =
          archiveCache0.getIfExists(Artifact(url), isSingleFile = false)
            .unsafeRun()(archiveCache0.cache.ec)

        def zip(entries: (String, Array[Byte])*): Array[Byte] = {
          val baos = new ByteArrayOutputStream
          Using.resource(new ZipOutputStream(baos)) { zos =>
            for ((name, content) <- entries) {
              zos.putNextEntry(new ZipEntry(name))
              zos.write(content)
              zos.closeEntry()
            }
          }
          baos.toByteArray
        }

        val hello    = "Hello\n".getBytes(StandardCharsets.UTF_8)
        val localDir = dir / "local"
        val archive  = localDir / "archive.zip"
        val other    = localDir / "other.zip"
        os.write(
          archive,
          zip("a/hello.txt" -> hello, "inner.zip" -> zip("b.txt" -> hello)),
          createFolders = true
        )
        os.write(other, zip("secret.txt" -> hello))
        val archiveUrl = archive.toNIO.toUri.toASCIIString

        for (subPath <- Seq("!a/hello.txt", "!inner.zip!b.txt"))
          get(archiveUrl + subPath) match {
            case Left(err) => throw new Exception(s"Getting $subPath", err)
            case Right(f)  => assert(os.read.bytes(os.Path(f)).toSeq == hello.toSeq)
          }

        val invalidSubPaths = Seq(
          "!" + other.toString + "!secret.txt",
          "!" + other.toString + "!",
          "!../other.zip!secret.txt",
          "!a/../../../local/other.zip!",
          "!inner.zip/..!a/hello.txt",
          "!inner.zip!../a/hello.txt",
          "!./inner.zip!b.txt",
          "!inner.zip/.!b.txt",
          "!!a/hello.txt"
        )
        for (subPath <- invalidSubPaths) {
          val url = archiveUrl + subPath
          for (res <- Seq(get(url), getIfExists(url)))
            res match {
              case Left(err) =>
                assert(err.getMessage.contains("Invalid path"))
              case Right(f) =>
                throw new Exception(s"Expected an error for $subPath, got $f")
            }
        }

        // nothing got extracted next to the local archives
        val listing = os.list(localDir).map(_.last).sorted
        assert(listing == Seq("archive.zip", "other.zip"))
      }
    }

    test("gzip integrity") {
      test("corrupt") {
        gzipIntegrityTest(truncate = false)
      }
      test("truncate") {
        gzipIntegrityTest(truncate = true)
      }
    }
  }

  val tests =
    if (notOnWindows && Properties.isWin)
      Tests {}
    else
      actualTests

}

object ArchiveCacheTests extends ArchiveCacheTests
