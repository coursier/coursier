package coursier.cache

import coursier.cache.TestUtil._
import coursier.util.{Artifact, Task}
import utest._

import java.nio.charset.StandardCharsets

import scala.concurrent.duration.{DurationInt, DurationLong}

/** Whether connections to a repository are reused after responses whose body we don't read
  *
  * The bodies are sent a bit after the headers: when they are already there by the time the
  * connection is closed, `HttpURLConnection` reads them on its own and reuses the connection, which
  * is what happens with a local server, but rarely does over TLS. Without the delay, these tests
  * would pass whatever `CacheUrl.closeConn` does.
  */
object FileCacheConnectionReuseTests extends TestSuite {

  private val content = "content".getBytes(StandardCharsets.UTF_8)

  private def testCache(dir: os.Path): FileCache[Task] =
    FileCache[Task]((dir / "cache").toIO).copy(
      checksums = Nil,
      cachePolicies = Seq(CachePolicy.FetchMissing),
      readTimeout = Some(30.seconds)
    )

  private def run(cache: FileCache[Task], url: String) =
    cache.file(Artifact(url)).run.unsafeRun(wrapExceptions = true)(cache.ec)

  private def delayedChunked(statusLine: String, headers: Seq[(String, String)], body: String) =
    RawHttpServer.Response(
      statusLine,
      ("Transfer-Encoding" -> "chunked") +: headers,
      body.getBytes(StandardCharsets.UTF_8),
      chunked = true,
      bodyDelay = Some(200.millis)
    )

  private def notFound(body: String) =
    delayedChunked("HTTP/1.1 404 Not Found", Seq("Content-Type" -> "text/html"), body)

  private def isNotFound(res: Either[ArtifactError, _]): Boolean =
    res match {
      case Left(_: ArtifactError.NotFound) => true
      case _                               => false
    }

  val tests = Tests {

    // Every 404 used to cost a new TCP and TLS connection, which made resolutions through several
    // repositories several times slower than through a single one
    test("reused after a 404") {
      val log = new RequestLog
      RawHttpServer.withRunningServer(log, keepAlive = true) { req =>
        if (req.path.startsWith("/missing")) notFound("<html>Not Found</html>")
        else RawHttpServer.ok(content)
      } { server =>
        withTmpDir { dir =>
          val cache = testCache(dir)

          assert(isNotFound(run(cache, s"${server.baseUrl}/missing/a.pom")))
          assert(isNotFound(run(cache, s"${server.baseUrl}/missing/b.pom")))
          val res = run(cache, s"${server.baseUrl}/found/c.pom")
          assert(res.isRight)

          assert(log.methodsAndPaths.map(_._2) == List(
            "/missing/a.pom",
            "/missing/b.pom",
            "/found/c.pom"
          ))
          val connections = server.connections
          assert(connections == 1)
        }
      }
    }

    test("reused after a redirection") {
      val log = new RequestLog
      RawHttpServer.withRunningServer(log, keepAlive = true) { req =>
        if (req.path == "/old/a.pom")
          delayedChunked(
            "HTTP/1.1 301 Moved Permanently",
            Seq("Location" -> "/new/a.pom"),
            "<html>Moved</html>"
          )
        else RawHttpServer.ok(content)
      } { server =>
        withTmpDir { dir =>
          val cache = testCache(dir)

          val res = run(cache, s"${server.baseUrl}/old/a.pom")
          assert(res.isRight)

          assert(log.methodsAndPaths.map(_._2) == List("/old/a.pom", "/new/a.pom"))
          val connections = server.connections
          assert(connections == 1)
        }
      }
    }

    // Reading it all would take longer than a new connection. The server sends only part of the
    // body and leaves the connection open, so reading it all would also wait for the read timeout.
    test("not reused after a large error body") {
      val log = new RequestLog
      RawHttpServer.withRunningServer(log, keepAlive = true) { req =>
        if (req.path.startsWith("/missing"))
          RawHttpServer.Response(
            "HTTP/1.1 404 Not Found",
            Seq("Transfer-Encoding" -> "chunked"),
            Array.fill[Byte](1024 * 1024)('x'.toByte),
            bodyBytesToSend = Some(256 * 1024),
            chunked = true
          )
        else RawHttpServer.ok(content)
      } { server =>
        withTmpDir { dir =>
          val cache = testCache(dir)

          val start = System.nanoTime()
          assert(isNotFound(run(cache, s"${server.baseUrl}/missing/a.pom")))
          val elapsed = (System.nanoTime() - start).nanos
          assert(elapsed < 20.seconds)

          val res = run(cache, s"${server.baseUrl}/found/b.pom")
          assert(res.isRight)

          val connections = server.connections
          assert(connections == 2)
        }
      }
    }
  }
}
