package coursier.docker.tests

import java.util.concurrent.atomic.AtomicInteger

import coursier.cache.{RawHttpServer, RequestLog}
import coursier.docker.DockerUtil
import utest._

object DockerTokenTests extends TestSuite {

  private[tests] def tokenResponse = RawHttpServer.ok("""{"token": "some-token"}""")

  private def withProperties[T](properties: (String, String)*)(f: => T): T = {
    val former = properties.map { case (k, _) => k -> sys.props.get(k) }
    for ((k, v) <- properties)
      sys.props(k) = v
    try f
    finally
      for ((k, valueOpt) <- former)
        valueOpt match {
          case Some(v) => sys.props(k) = v
          case None    => sys.props -= k
        }
  }

  /** Gets a token through a proxy that answers with `handler` */
  private[tests] def checkProxy(
    properties: (String, String)*
  )(handler: RequestLog.Entry => RawHttpServer.Response): Unit =
    RawHttpServer.withServer(new RequestLog)(handler) { proxyUrl =>
      val uri     = new java.net.URI(proxyUrl)
      val address = Seq("http.proxyHost" -> uri.getHost, "http.proxyPort" -> uri.getPort.toString)
      val token = withProperties(address ++ properties: _*) {
        DockerUtil.token("http://auth.example.invalid/token", "library/alpine")
      }
      assert(token == "some-token")
    }

  val tests = Tests {

    test("redirection") {
      RawHttpServer.withServer(new RequestLog) { entry =>
        if (entry.path.startsWith("/token"))
          RawHttpServer.Response(
            "HTTP/1.1 307 Temporary Redirect",
            Seq("Location" -> "/other", "Content-Length" -> "0")
          )
        else tokenResponse
      } { baseUrl =>
        val token = DockerUtil.token(s"$baseUrl/token", "library/alpine")
        assert(token == "some-token")
      }
    }

    test("retry") {
      val attempts = new AtomicInteger
      RawHttpServer.withServer(new RequestLog) { _ =>
        if (attempts.incrementAndGet() == 1)
          // larger than what's buffered on Scala Native
          RawHttpServer.ok(new Array[Byte](2 * 1024 * 1024))
            .copy(statusLine = "HTTP/1.1 503 Service Unavailable")
        else tokenResponse
      } { baseUrl =>
        val token = DockerUtil.token(s"$baseUrl/token", "library/alpine")
        assert(token == "some-token")
        assert(attempts.get() == 2)
      }
    }

    test("proxy") {
      checkProxy()(_ => tokenResponse)
    }
  }
}
