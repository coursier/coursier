package coursier.docker.tests

import coursier.cache.RawHttpServer
import utest._

/** Native only, as proxy credentials go through a JVM-wide `Authenticator` on the JVM */
object DockerTokenProxyAuthTests extends TestSuite {

  val tests = Tests {
    test("proxy credentials") {
      val properties = Seq("http.proxyUser" -> "user", "http.proxyPassword" -> "pass")
      DockerTokenTests.checkProxy(properties: _*) { entry =>
        val authorized = entry.headers.exists {
          case (k, v) =>
            k.equalsIgnoreCase("Proxy-Authorization") && v == "Basic dXNlcjpwYXNz"
        }
        if (authorized) DockerTokenTests.tokenResponse
        else
          RawHttpServer.Response(
            "HTTP/1.1 407 Proxy Authentication Required",
            Seq("Proxy-Authenticate" -> "Basic realm=\"proxy\"", "Content-Length" -> "0")
          )
      }
    }
  }
}
