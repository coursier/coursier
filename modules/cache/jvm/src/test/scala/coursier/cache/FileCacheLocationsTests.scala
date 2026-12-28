package coursier.cache

import cats.effect.IO
import coursier.cache.TestUtil._
import coursier.util.{Artifact, Task}
import org.http4s.HttpRoutes
import org.http4s.dsl.io._
import utest._

import java.util.concurrent.{CountDownLatch, TimeUnit}

// JVM only, as this needs a server handling requests concurrently, which RawHttpServer doesn't
object FileCacheLocationsTests extends TestSuite {

  private val content = "the artifact content"

  val tests = Tests {

    test("caches at different locations don't wait for each other") {

      // the server only answers once it got requests from both caches

      val bothRequested = new CountDownLatch(2)
      val routes = HttpRoutes.of[IO] {
        case GET -> Root / "dir" / "foo.jar" =>
          IO.blocking {
            bothRequested.countDown()
            bothRequested.await(10L, TimeUnit.SECONDS)
          }.flatMap {
            case true  => Ok(content)
            case false => InternalServerError("Got no concurrent request")
          }
        case HEAD -> Root / "dir" / "foo.jar" => Ok(content)
      }

      withHttpServer(routes) { serverUri =>
        withTmpDir { dir =>
          val artifact = Artifact((serverUri / "dir" / "foo.jar").renderString)
          val results = runConcurrently(2) { idx =>
            val cache = FileCache[Task]((dir / s"cache-$idx").toIO).copy(
              checksums = Nil,
              cachePolicies = Seq(CachePolicy.FetchMissing),
              retry = 1
            )
            cache.file(artifact).run.unsafeRun(wrapExceptions = true)(cache.ec)
          }
          for (res <- results) {
            val f = res.fold(e => throw new Exception(e.describe), identity)
            assert(os.read(os.Path(f)) == content)
          }
        }
      }
    }
  }
}
