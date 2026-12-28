package coursier.cache

import coursier.cache.TestUtil._
import coursier.util.{Artifact, Task}
import utest._

import java.io.File
import java.time.{Clock, Instant, LocalDateTime, ZoneOffset}
import java.util.concurrent.TimeUnit

import scala.concurrent.duration.Duration

/** Behavioural baseline for cached download errors - the `.error` side files.
  *
  * Only incidentally covered before, by one case in `FileCacheTests`. As everywhere else in these
  * suites, the assertions are on the requests the server sees: the whole point of an `.error` file
  * is to *not* issue a request, which is invisible to a content-only assertion.
  *
  * Two details of the current implementation shape most of what follows, and are pinned here rather
  * than endorsed:
  *   - the `.error` short-circuit lives in `Downloader.shouldDownload`, which the `FetchMissing`
  *     and `ForceDownload` branches of `downloadUrl` never call - so those two policies ignore
  *     cached errors entirely;
  *   - `.error` files are stamped from the cache's `Clock` when written, and their TTL is checked
  *     against it, like `.checked` files. Most tests below still stamp `.error` explicitly.
  */
object FileCacheErrorTests extends TestSuite {

  private val zone = ZoneOffset.UTC

  private val ttl = Duration(24L, TimeUnit.HOURS)

  private val t0 = LocalDateTime.of(2024, 1, 1, 12, 0, 0).toInstant(zone)

  private def hoursIn(h: Long): Instant = t0.plusSeconds(h * 3600L)

  private val jarContent = "the artifact"
  private val pomContent = "the metadata"

  private final class ServerState {

    /** Whether `/dir/foo.jar` is on the server. `/dir/foo.pom` always is. */
    @volatile var found: Boolean = false

    /** Whether the server hangs up on every request without answering. */
    @volatile var dropConnections: Boolean = false
  }

  private def handler(state: ServerState)(entry: RequestLog.Entry): RawHttpServer.Response =
    if (state.dropConnections)
      // RawHttpServer closes the connection, with no response, when the handler throws
      throw new java.io.IOException("dropping the connection")
    else
      entry.path match {
        case "/dir/foo.jar" if state.found => RawHttpServer.ok(jarContent)
        case "/dir/foo.pom"                => RawHttpServer.ok(pomContent)
        case _                             => RawHttpServer.notFound
      }

  private final class Ctx(
    val state: ServerState,
    val log: RequestLog,
    val base: FileCache[Task],
    val jarUrl: String,
    val pomUrl: String
  ) {

    /** Runs one fetch at `instant`, and returns the requests it issued along with its result. */
    def at(
      instant: Instant,
      policy: CachePolicy,
      artifact: Artifact
    ): (List[String], Either[ArtifactError, File]) = {
      log.reset()
      val cache = base.copy(
        cachePolicies = Seq(policy),
        clock = Clock.fixed(instant, zone)
      )
      val res = cache
        .file(artifact).run
        .unsafeRun(wrapExceptions = true)(cache.ec)
      (log.methods, res)
    }

    def jar: Artifact = Artifact(jarUrl)
    def pom: Artifact = Artifact(pomUrl)

    /** Puts `/dir/foo.pom` in cache, so that it can act as a reference file. */
    def seedPom(): Unit = {
      val (_, res) = at(t0, CachePolicy.FetchMissing, pom)
      assert(res.isRight)
    }

    def errorFile: File = {
      val f = base.localFile(jarUrl)
      new File(f.getParentFile, s".${f.getName}.error")
    }

    /** Aligns the `.error` file's timestamp with the clock the cache is driven by. */
    def stampErrorAt(instant: Instant): Unit = {
      assert(errorFile.exists())
      assert(errorFile.setLastModified(instant.toEpochMilli))
    }
  }

  private def withSetup[T](f: Ctx => T): T = {
    val log   = new RequestLog
    val state = new ServerState
    RawHttpServer.withServer(log)(handler(state)) { baseUrl =>
      withTmpDir { dir =>
        val base = FileCache[Task]((dir / "cache").toIO).copy(
          checksums = Nil,
          ttl = Some(ttl)
        )
        f(new Ctx(
          state,
          log,
          base,
          s"$baseUrl/dir/foo.jar",
          s"$baseUrl/dir/foo.pom"
        ))
      }
    }
  }

  private def assertNotFound(res: Either[ArtifactError, File]): ArtifactError.NotFound =
    res match {
      case Left(nf: ArtifactError.NotFound) => nf
      case other                            => sys.error(s"Expected a not-found error, got $other")
    }

  val tests = Tests {

    test("a permanent not-found is remembered in a .error file") {
      withSetup { ctx =>

        val changing = ctx.jar.copy(changing = true)

        val (requests, res) = ctx.at(t0, CachePolicy.Update, changing)
        assert(requests == List("GET"))
        assert(assertNotFound(res).permanent.contains(true))
        assert(ctx.errorFile.exists())
        assert(ctx.errorFile.length() == 0L)

        ctx.stampErrorAt(t0)

        // within the TTL: the remembered error answers, without any request
        val (requests0, res0) = ctx.at(hoursIn(1), CachePolicy.Update, changing)
        assert(requests0 == Nil)
        // the cached error isn't reported as permanent - only the fresh one is
        assert(assertNotFound(res0).permanent.isEmpty)
      }
    }

    test("a cached error expires with the TTL") {
      withSetup { ctx =>

        val changing = ctx.jar.copy(changing = true)

        assert(ctx.at(t0, CachePolicy.Update, changing)._1 == List("GET"))
        ctx.stampErrorAt(t0)

        // more than a TTL later, the error is not trusted any more and the server is asked again
        val (requests, res) = ctx.at(hoursIn(25), CachePolicy.Update, changing)
        assert(requests == List("GET"))
        assert(assertNotFound(res).permanent.contains(true))
        assert(ctx.errorFile.exists())
      }
    }

    test("an infinite TTL never expires a cached error") {
      withSetup { ctx =>

        val changing = ctx.jar.copy(changing = true)
        val base     = ctx.base

        assert(ctx.at(t0, CachePolicy.Update, changing)._1 == List("GET"))
        ctx.stampErrorAt(t0)

        val infiniteTtl =
          new Ctx(ctx.state, ctx.log, base.withTtl(Duration.Inf), ctx.jarUrl, ctx.pomUrl)
        val (requests, res) =
          infiniteTtl.at(hoursIn(24L * 365L * 10L), CachePolicy.Update, changing)
        assert(requests == Nil)
        assertNotFound(res)
      }
    }

    test("a successful download deletes the cached error") {
      withSetup { ctx =>

        val changing = ctx.jar.copy(changing = true)

        assert(ctx.at(t0, CachePolicy.Update, changing)._1 == List("GET"))
        ctx.stampErrorAt(t0)

        ctx.state.found = true

        // the TTL has to expire first, otherwise nothing is even attempted
        val (requests, res) = ctx.at(hoursIn(25), CachePolicy.Update, changing)
        assert(requests == List("GET"))
        val f = res.fold(e => throw new Exception(e.describe), identity)
        assert(os.read(os.Path(f)) == jarContent)
        assert(!ctx.errorFile.exists())
      }
    }

    test("errors are only cached when asked for") {

      test("a plain artifact leaves no .error behind") {
        withSetup { ctx =>
          val (requests, res) = ctx.at(t0, CachePolicy.Update, ctx.jar)
          assert(requests == List("GET"))
          assertNotFound(res)
          assert(!ctx.errorFile.exists())

          // … so the next fetch goes to the server again
          val (requests0, _) = ctx.at(hoursIn(1), CachePolicy.Update, ctx.jar)
          assert(requests0 == List("GET"))
        }
      }

      test("the cache-errors extra opts a non-changing artifact in") {
        withSetup { ctx =>
          val artifact = ctx.jar.copy(extra = Map("cache-errors" -> ctx.jar))

          val (requests, _) = ctx.at(t0, CachePolicy.Update, artifact)
          assert(requests == List("GET"))
          assert(ctx.errorFile.exists())
          ctx.stampErrorAt(t0)

          val (requests0, res0) = ctx.at(hoursIn(1), CachePolicy.Update, artifact)
          assert(requests0 == Nil)
          assertNotFound(res0)
        }
      }
    }

    test("a metadata reference file") {

      test("makes a cached error permanent within the TTL") {
        withSetup { ctx =>
          ctx.seedPom()

          // neither changing nor cache-errors: it is the reference file in cache that enables
          // remembering the error
          val artifact = ctx.jar.copy(extra = Map("metadata" -> ctx.pom))

          val (requests, _) = ctx.at(t0, CachePolicy.Update, artifact)
          assert(requests == List("GET"))
          assert(ctx.errorFile.exists())
          // stamped from the cache clock when written
          assert(ctx.errorFile.lastModified() == t0.toEpochMilli)

          val (requests0, res0) = ctx.at(hoursIn(1), CachePolicy.Update, artifact)
          assert(requests0 == Nil)
          assert(assertNotFound(res0).permanent.contains(true))
        }
      }

      test("doesn't hide an artifact that appears after the TTL") {
        withSetup { ctx =>
          ctx.seedPom()

          val artifact = ctx.jar.copy(extra = Map("metadata" -> ctx.pom))

          // a 404, possibly transient or spoofed, gets remembered
          val (requests, res) = ctx.at(t0, CachePolicy.Update, artifact)
          assert(requests == List("GET"))
          assertNotFound(res)
          assert(ctx.errorFile.exists())

          ctx.state.found = true

          // within the TTL, the remembered error still answers, without any request
          val (requests0, res0) = ctx.at(hoursIn(1), CachePolicy.Update, artifact)
          assert(requests0 == Nil)
          assertNotFound(res0)

          // past the TTL, the server is asked again, and the artifact is fetched
          val (requests1, res1) = ctx.at(hoursIn(25), CachePolicy.Update, artifact)
          assert(requests1 == List("GET"))
          val f = res1.fold(e => throw new Exception(e.describe), identity)
          assert(os.read(os.Path(f)) == jarContent)
          assert(!ctx.errorFile.exists())
        }
      }

      test("is re-checked with a zero TTL") {
        withSetup { ctx =>
          ctx.seedPom()

          val artifact = ctx.jar.copy(extra = Map("metadata" -> ctx.pom))

          assert(ctx.at(t0, CachePolicy.Update, artifact)._1 == List("GET"))
          assert(ctx.errorFile.exists())

          ctx.state.found = true

          val zeroTtl =
            new Ctx(ctx.state, ctx.log, ctx.base.withTtl(Duration.Zero), ctx.jarUrl, ctx.pomUrl)
          val (requests, res) = zeroTtl.at(t0.plusSeconds(1L), CachePolicy.Update, artifact)
          assert(requests == List("GET"))
          val f = res.fold(e => throw new Exception(e.describe), identity)
          assert(os.read(os.Path(f)) == jarContent)
        }
      }

      test("turns a transient download error into the cached not-found") {

        // The branch at Downloader.scala:641. It is only reachable under a policy that doesn't go
        // through `shouldDownload` - `FetchMissing` here - since `shouldDownload` would answer from
        // the `.error` file before any connection is attempted.

        val log   = new RequestLog
        val state = new ServerState

        withTmpDir { dir =>

          val base = FileCache[Task]((dir / "cache").toIO).copy(
            checksums = Nil,
            ttl = Some(ttl),
            // a single attempt, so that the connection failure surfaces without waiting out the
            // retry backoff
            retry = 0
          )

          RawHttpServer.withServer(log)(handler(state)) { baseUrl =>
            val ctx = new Ctx(
              state,
              log,
              base,
              s"$baseUrl/dir/foo.jar",
              s"$baseUrl/dir/foo.pom"
            )
            ctx.seedPom()
            val artifact      = ctx.jar.copy(extra = Map("metadata" -> ctx.pom))
            val (requests, _) = ctx.at(t0, CachePolicy.FetchMissing, artifact)
            assert(requests == List("GET"))
            assert(ctx.errorFile.exists())

            // the server now hangs up on every request, so the download fails with an IOException.
            // (Shutting the server down instead isn't reliable: tests running in parallel can bind
            // its port again in the meantime, and answer with a 404.)
            state.dropConnections = true

            val (_, res) = ctx.at(hoursIn(1), CachePolicy.FetchMissing, artifact)
            val nf       = assertNotFound(res)
            assert(nf.permanent.contains(true))
            // the download error is kept as the cause, rather than reported as the error
            assert(Option(nf.getCause).exists(_.isInstanceOf[ArtifactError.DownloadError]))
            // and the cached error survives the transient failure
            assert(ctx.errorFile.exists())
          }
        }
      }

      test("keeps the cached not-found when the host is found unreachable") {

        // Same as above, but for a request that isn't sent at all, as other downloads already
        // failed to connect to the host

        val log   = new RequestLog
        val state = new ServerState

        withTmpDir { dir =>

          val base = FileCache[Task]((dir / "cache").toIO).copy(
            checksums = Nil,
            ttl = Some(ttl),
            retry = 0
          )

          val (jarUrl, pomUrl) =
            RawHttpServer.withServer(log)(handler(state)) { baseUrl =>
              val ctx = new Ctx(
                state,
                log,
                base,
                s"$baseUrl/dir/foo.jar",
                s"$baseUrl/dir/foo.pom"
              )
              ctx.seedPom()
              val artifact      = ctx.jar.copy(extra = Map("metadata" -> ctx.pom))
              val (requests, _) = ctx.at(t0, CachePolicy.FetchMissing, artifact)
              assert(requests == List("GET"))
              assert(ctx.errorFile.exists())
              (ctx.jarUrl, ctx.pomUrl)
            }

          val throttle = HostThrottle(
            initialDelay = Duration(1L, TimeUnit.SECONDS),
            maxDelay = None,
            delayMultiplier = 2.0,
            maxRetryAfter = None,
            clock = Clock.systemUTC(),
            unreachableAfter = Some(1),
            unreachableFor = Duration(1L, TimeUnit.HOURS)
          )
          throttle.connectionFailed(jarUrl, throttle.connectionMark(jarUrl))
          assert(throttle.unreachable(jarUrl).nonEmpty)

          val ctx      = new Ctx(state, log, base.copy(hostThrottle = throttle), jarUrl, pomUrl)
          val artifact = ctx.jar.copy(extra = Map("metadata" -> ctx.pom))

          val (_, res) = ctx.at(hoursIn(1), CachePolicy.FetchMissing, artifact)
          val nf       = assertNotFound(res)
          assert(nf.permanent.contains(true))
          assert(ctx.errorFile.exists())
        }
      }
    }

    test("FetchMissing ignores cached errors") {

      // Pinned as a baseline rather than endorsed: `Downloader.downloadUrl`'s `FetchMissing` branch
      // goes straight from `checkFileExists` to `remoteKeepErrors`, never calling `shouldDownload`,
      // so the `.error` file it writes is only ever read back by the update policies.

      withSetup { ctx =>

        val changing = ctx.jar.copy(changing = true)

        assert(ctx.at(t0, CachePolicy.FetchMissing, changing)._1 == List("GET"))
        assert(ctx.errorFile.exists())
        ctx.stampErrorAt(t0)

        val (requests, _) = ctx.at(hoursIn(1), CachePolicy.FetchMissing, changing)
        assert(requests == List("GET"))
      }
    }

    test("a cached error doesn't hide a file that is in cache") {
      withSetup { ctx =>

        val changing = ctx.jar.copy(changing = true)

        ctx.state.found = true
        assert(ctx.at(t0, CachePolicy.FetchMissing, changing)._2.isRight)

        // an .error left over from some earlier failure, next to the artifact itself
        os.write(os.Path(ctx.errorFile), Array.emptyByteArray)
        ctx.stampErrorAt(t0)

        // LocalOnly doesn't consult it either - the file is served from cache
        val (requests, res) = ctx.at(hoursIn(1), CachePolicy.LocalOnly, changing)
        assert(requests == Nil)
        val f = res.fold(e => throw new Exception(e.describe), identity)
        assert(os.read(os.Path(f)) == jarContent)
      }
    }
  }
}
