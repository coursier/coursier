package coursier.cache

import coursier.cache.TestUtil._
import coursier.util.{Artifact, Task}
import utest._

import java.nio.file.Files
import java.nio.file.attribute.{BasicFileAttributeView, FileTime}
import java.time.{Clock, Instant, ZoneOffset}
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit

import scala.concurrent.duration.Duration
import scala.util.Properties

object CacheUsageTests extends TestSuite {

  private val t0 = Instant.parse("2024-01-01T12:00:00Z")

  /** `n` days after t0 */
  private def day(n: Long): Instant = t0.plus(n, ChronoUnit.DAYS)

  private final class Ctx(val cacheDir: os.Path, val srcDir: os.Path) {

    def cache(now: Instant): FileCache[Task] =
      FileCache[Task](cacheDir.toIO).copy(
        checksums = Nil,
        cachePolicies = Seq(CachePolicy.FetchMissing),
        localArtifactsShouldBeCached = true,
        ttl = Some(Duration(24L, TimeUnit.HOURS)),
        clock = Clock.fixed(now, ZoneOffset.UTC)
      )

    /** Fetches `name` from the source directory, and returns its directory in the cache */
    def fetch(name: String, now: Instant): os.Path = {
      val src = srcDir / os.SubPath(name)
      if (!os.exists(src))
        os.write(src, name, createFolders = true)
      val cache0 = cache(now)
      val f = cache0.file(Artifact(fileUrl(src))).run.unsafeRun(wrapExceptions = true)(cache0.ec)
        .fold(e => throw new Exception(e.describe), identity)
      val dir = os.Path(f) / os.up
      // like files fetched at `now`, rather than when the test runs
      for (p <- os.list(dir) if os.isFile(p) && p.last != CacheUsage.markerName)
        os.mtime.set(p, now.toEpochMilli)
      dir
    }

    def marker(dir: os.Path): os.Path = dir / CacheUsage.markerName

    /** Sets the last access time of `path`, or of the files of the directory `path` */
    def setAccessTimes(path: os.Path, time: Instant): Unit = {
      val files = if (os.isDir(path)) os.list(path).filter(os.isFile) else Seq(path)
      for (f <- files)
        Files.getFileAttributeView(f.toNIO, classOf[BasicFileAttributeView])
          .setTimes(null, FileTime.from(time), null)
    }

    def lastUsed(dir: os.Path): Instant = Instant.ofEpochMilli(os.mtime(marker(dir)))

    def prune(now: Instant, olderThanDays: Long, dryRun: Boolean = false): CacheUsage.PruneResult =
      CacheUsage.prune(cacheDir.toNIO, now.minus(olderThanDays, ChronoUnit.DAYS), dryRun)
  }

  private def withCtx[T](f: Ctx => T): T =
    withTmpDir { dir =>
      f(new Ctx(dir / "cache", dir / "src"))
    }

  val tests = Tests {

    test("marking") {

      test("a downloaded file marks its directory as used") {
        withCtx { ctx =>
          val dir = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          assert(ctx.lastUsed(dir) == t0)
        }
      }

      test("a cache hit marks its directory as used") {
        withCtx { ctx =>
          val dir = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          ctx.fetch("lib/1.0/lib-1.0.jar", day(2))
          assert(ctx.lastUsed(dir) == day(2))
        }
      }

      test("files outside of the cache aren't marked") {
        withCtx { ctx =>
          val src = ctx.srcDir / "lib.jar"
          os.write(src, "lib", createFolders = true)
          val cache0 = ctx.cache(t0).copy(localArtifactsShouldBeCached = false)
          cache0.file(Artifact(fileUrl(src))).run.unsafeRun(wrapExceptions = true)(cache0.ec)
          assert(!os.exists(ctx.srcDir / CacheUsage.markerName))
        }
      }

      test("a read-only directory doesn't make fetching fail") {
        // setWritable(false) has no effect on directories on Windows
        if (Properties.isWin) "disabled"
        else withCtx { ctx =>
          val dir = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          os.remove(ctx.marker(dir))
          dir.toIO.setWritable(false)
          try {
            ctx.fetch("lib/1.0/lib-1.0.jar", day(2))
            assert(!os.exists(ctx.marker(dir)))
          }
          finally dir.toIO.setWritable(true)
        }
      }
    }

    test("markUsed") {

      test("marks the directories of reused files as used") {
        withCtx { ctx =>
          val dir = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          val res = ctx.cache(day(10)).markUsed(Seq((dir / "lib-1.0.jar").toNIO))
          assert(res)
          assert(ctx.lastUsed(dir) == day(10))
        }
      }

      test("returns false if a file was pruned in the meantime") {
        withCtx { ctx =>
          val old    = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          val recent = ctx.fetch("lib/2.0/lib-2.0.jar", day(20))
          ctx.prune(day(40), 30)

          val res = ctx.cache(day(40)).markUsed(
            Seq((recent / "lib-2.0.jar").toNIO, (old / "lib-1.0.jar").toNIO)
          )
          assert(!res)
          assert(!os.exists(old))
        }
      }

      test("doesn't mark files outside of the cache") {
        withCtx { ctx =>
          val src = ctx.srcDir / "lib.jar"
          os.write(src, "lib", createFolders = true)
          assert(ctx.cache(t0).markUsed(Seq(src.toNIO)))
          assert(!os.exists(ctx.srcDir / CacheUsage.markerName))
        }
      }
    }

    test("pruning") {

      test("removes the directories not used for longer than the delay") {
        withCtx { ctx =>
          val old    = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          val recent = ctx.fetch("lib/2.0/lib-2.0.jar", day(20))

          val res = ctx.prune(day(40), 30)

          assert(!os.exists(old))
          assert(os.exists(recent / "lib-2.0.jar"))
          assert(res.removedFiles >= 1)
        }
      }

      test("keeps the auxiliary files of kept artifacts") {
        withCtx { ctx =>
          val dir    = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          val before = os.list(dir).map(_.last).sorted

          ctx.prune(day(10), 30)

          assert(os.list(dir).map(_.last).sorted == before)
        }
      }

      test("removes directories without marker whose files weren't accessed since the cutoff") {
        withCtx { ctx =>
          val dir = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          os.remove(ctx.marker(dir))
          ctx.setAccessTimes(dir, day(5))

          ctx.prune(day(40), 30)
          assert(!os.exists(dir))
        }
      }

      test("keeps directories without marker with a file accessed since the cutoff") {
        withCtx { ctx =>
          val dir = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          os.remove(ctx.marker(dir))
          ctx.setAccessTimes(dir, day(5))
          ctx.setAccessTimes(dir / "lib-1.0.jar", day(35))

          ctx.prune(day(40), 30)
          assert(os.exists(dir / "lib-1.0.jar"))
        }
      }

      test("dry run doesn't change anything") {
        withCtx { ctx =>
          val dir = ctx.fetch("lib/1.0/lib-1.0.jar", t0)
          val res = ctx.prune(day(40), 30, dryRun = true)
          assert(res.removedFiles >= 1)
          assert(os.exists(dir / "lib-1.0.jar"))
        }
      }

      test("handles a missing cache directory") {
        withCtx { ctx =>
          val res = ctx.prune(t0, 30)
          assert(res == CacheUsage.PruneResult(0, 0L))
        }
      }
    }
  }
}
