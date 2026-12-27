package coursier.cache

import coursier.cache.TestUtil._
import coursier.cache.internal.PlatformUnArchiver.ArchiverException
import coursier.paths.CachePath
import coursier.util.{Artifact, Task}
import utest._

import scala.util.{Failure, Properties, Try}

object ArchiveCacheSymbolicLinkTests extends TestSuite {

  private def writeTar(dest: os.Path, entries: Seq[(String, Either[String, String])]): Unit =
    os.write.over(
      dest,
      TestArchives.tar {
        entries.map {
          case (name, Left(text))    => TestEntry(name, text)
          case (name, Right(target)) => TestEntry.link(name, target)
        }
      },
      createFolders = true
    )

  private final case class Setup(
    archiveCache: ArchiveCache[Task],
    archive: os.Path,
    victim: os.Path
  ) {
    def artifact: Artifact = Artifact(archive.toNIO.toUri.toASCIIString)
    def get(): Either[ArtifactError, os.Path] =
      archiveCache.get(artifact).unsafeRun()(archiveCache.cache.ec).map(os.Path(_))
    // where the archive cache extracts the archive
    def extractionDir: os.Path =
      os.Path(CachePath.localFile(artifact.url, archiveCache.location, null, true))
    def checkVictim(): Unit = {
      assert(os.isDir(victim))
      assert(os.read(victim / "precious.txt") == "precious")
    }
  }

  private def withSetup[T](f: Setup => T): T =
    withTmpDir { dir =>
      val victim = dir / "victim"
      os.write(victim / "precious.txt", "precious", createFolders = true)
      val archiveCache = ArchiveCache.create[Task]((dir / "arc").toIO)
        .copy(cache = FileCache[Task]((dir / "cache").toIO))
      f(Setup(archiveCache, dir / "archives" / "archive.tar", victim))
    }

  private def checkRejected(entries: Seq[(String, Either[String, String])]): Unit =
    withSetup { setup =>
      writeTar(setup.archive, entries)
      // twice, so that the second run cleans up what the first one left behind
      for (_ <- 1 to 2) {
        Try(setup.get()) match {
          case Failure(ex: ArchiverException) =>
            assert(ex.getMessage.contains("Symbolic link"))
          case other =>
            throw new Exception(s"Expected extraction to fail, got $other")
        }
        setup.checkVictim()
      }
      assert(!os.exists(setup.extractionDir))
    }

  // Either extraction fails, or none of the links that were extracted leads outside of the archive
  private def checkRejectedOrSafe(entries: Seq[(String, Either[String, String])]): Unit =
    withSetup { setup =>
      writeTar(setup.archive, entries)
      Try(setup.get()).toOption.flatMap(_.toOption) match {
        case None => assert(!os.exists(setup.extractionDir))
        case Some(dir) =>
          val links = os.walk(dir).filter(os.isLink(_))
          val outside = links.filter { link =>
            val target = os.Path(java.nio.file.Paths.get(
              (link / os.up).toNIO.toRealPath().toString,
              os.readLink(link).toString
            ).normalize)
            !target.startsWith(os.Path(dir.toNIO.toRealPath()))
          }
          assert(outside.isEmpty)
      }
      setup.checkVictim()
    }

  val tests =
    if (Properties.isWin) Tests {} // creating symbolic links requires specific rights there
    else
      Tests {

        test("links inside archive accepted") {
          withSetup { setup =>
            writeTar(
              setup.archive,
              Seq(
                "sub/file"     -> Left("content"),
                "a"            -> Right("sub/file"),
                "self"         -> Right("."),
                "sub/up"       -> Right("../a"),
                "sub/parent"   -> Right(".."),
                "sub/through"  -> Right("parent/sub/file"),
                "sub/dangling" -> Right("../nope/nope")
              )
            )
            val dir = setup.get().fold(e => throw new Exception(e), identity)
            assert(os.read(dir / "a") == "content")
            assert(os.read(dir / "sub" / "up") == "content")
            assert(os.read(dir / "sub" / "through") == "content")
            assert(os.isLink(dir / "sub" / "dangling"))
          }
        }

        test("destination going through a symbolic link") {
          withTmpDir { dir =>
            os.makeDir.all(dir / "a")
            os.makeDir.all(dir / "b" / "inner")
            os.symlink(dir / "a" / "link", dir / "b" / "inner")
            def extract(entries: (String, Either[String, String])*): Unit = {
              writeTar(dir / "archive.tar", entries)
              // that's b/out
              val dest = new java.io.File((dir / "a").toIO, "link/../out")
              UnArchiver.default()
                .extract(ArchiveType.Tar, (dir / "archive.tar").toIO, dest, overwrite = false)
            }
            extract(
              "sub/file" -> Left("content"),
              "s"        -> Right("sub/file"),
              "sub/up"   -> Right("..")
            )
            assert(os.read(dir / "b" / "out" / "s") == "content")
            assert(!os.exists(dir / "a" / "out"))
            // links extracted earlier are taken into account
            Try(extract("s2" -> Right("sub/up/.."))) match {
              case Failure(_: ArchiverException) =>
              case other => throw new Exception(s"Expected extraction to fail, got $other")
            }
          }
        }

        test("absolute link rejected") {
          withSetup { setup =>
            writeTar(setup.archive, Seq("s" -> Right(setup.victim.toString)))
            Try(setup.get()) match {
              case Failure(ex: ArchiverException) =>
                assert(ex.getMessage.contains("absolute target"))
              case other =>
                throw new Exception(s"Expected extraction to fail, got $other")
            }
            setup.checkVictim()
          }
        }

        test("relative link outside archive rejected") {
          checkRejected(Seq("s" -> Right("../../../victim")))
          checkRejected(Seq("sub/s" -> Right("../..")))
          checkRejected(Seq("sub/s" -> Right("./../x/../../y")))
        }

        test("link outside archive rejected before being extracted") {
          withSetup { setup =>
            writeTar(setup.archive, Seq("s" -> Right("../victim"), "file" -> Left("content")))
            Try(setup.get()) match {
              case Failure(_: ArchiverException) =>
              case other =>
                throw new Exception(s"Expected extraction to fail, got $other")
            }
            val tmp = os.Path(CachePath.temporaryFile(setup.extractionDir.toIO))
            // the partial extraction is removed on failure
            assert(!os.exists(tmp))
            setup.checkVictim()
          }
        }

        test("relative link outside archive through other link rejected") {
          // sub/c resolves to the extraction directory, sub/b to its parent
          checkRejected(
            Seq(
              "sub/file" -> Left("content"),
              "sub/c"    -> Right(".."),
              "sub/b"    -> Right("c/../victim")
            )
          )
        }

        // `p/q/d/../s` is `s` rather than `p/q/s`, as `p/q/d` is a link to a top-level directory
        test("relative link outside archive under other link rejected") {
          checkRejectedOrSafe(
            Seq(
              "z/file" -> Left("content"),
              "p/q/f"  -> Left("content"),
              "p/q/d"  -> Right("../../z"),
              // valid if created under p/q, but not at the top-level
              "p/q/d/../s" -> Right("../../victim")
            )
          )
        }

        test("entries outside of the extraction directory rejected") {
          for (name <- Seq("../escaped", "a/../../escaped", "/escaped", "l/../../escaped"))
            withSetup { setup =>
              writeTar(
                setup.archive,
                Seq("dir/file" -> Left("content"), "l" -> Right("dir"), name -> Left("content"))
              )
              assert(Try(setup.get()).isFailure)
              val escaped = os.walk(setup.victim / os.up).filter(_.last == "escaped")
              assert(escaped.isEmpty)
              assert(!os.exists(setup.extractionDir))
            }
        }

        test("symbolic link loop rejected") {
          checkRejected(Seq("a" -> Right("b"), "b" -> Right("a")))
        }

        test("leftover temporary directory not followed") {
          withSetup { setup =>
            writeTar(setup.archive, Seq("file" -> Left("content")))
            // A temporary directory left by a previous failed extraction, with an escaping link
            val tmp = os.Path(CachePath.temporaryFile(setup.extractionDir.toIO))
            os.makeDir.all(tmp)
            os.symlink(tmp / "s", setup.victim)
            val dir = setup.get().fold(e => throw new Exception(e), identity)
            assert(os.read(dir / "file") == "content")
            assert(!os.exists(tmp, followLinks = false))
            setup.checkVictim()
          }
        }

        test("former extraction directory not followed") {
          withSetup { setup =>
            writeTar(setup.archive, Seq("file" -> Left("content")))
            val dir = setup.get().fold(e => throw new Exception(e), identity)
            // Escaping link left by an extraction made by an earlier coursier version
            os.symlink(dir / "s", setup.victim)
            // Archive changed, so that it gets extracted again
            writeTar(setup.archive, Seq("file" -> Left("new content")))
            os.mtime.set(setup.archive, os.mtime(dir) + 10000L)
            val dir0 = setup.get().fold(e => throw new Exception(e), identity)
            assert(dir0 == dir)
            assert(os.read(dir / "file") == "new content")
            assert(!os.exists(dir / "s", followLinks = false))
            setup.checkVictim()
          }
        }
      }
}
