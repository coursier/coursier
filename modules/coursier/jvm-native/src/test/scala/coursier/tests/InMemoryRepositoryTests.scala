package coursier.tests

import java.net.{InetAddress, ServerSocket}
import java.nio.charset.StandardCharsets

import coursier.cache.CacheUrl
import coursier.util.InMemoryRepository
import utest._

object InMemoryRepositoryTests extends TestSuite {

  /** Rejects HEAD requests, redirects `/redirect/…` to `/…`, and only has `/found` */
  private def withServer[T](f: String => T): T = {
    val server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val thread = new Thread("in-memory-repository-tests") {
      setDaemon(true)
      override def run(): Unit =
        try
          while (true) {
            val socket = server.accept()
            try {
              val in = socket.getInputStream
              val b  = new StringBuilder
              var c  = 0
              while (!b.endsWith("\r\n\r\n") && { c = in.read(); c >= 0 })
                b.append(c.toChar)
              val response = b.result().split(" ").take(2) match {
                case Array("GET", "/found") => "200 OK"
                case Array("GET", path) if path.startsWith("/redirect/") =>
                  s"302 Found\r\nLocation: ${path.stripPrefix("/redirect")}"
                case Array("GET", _) => "404 Not Found"
                case _               => "405 Method Not Allowed"
              }
              val fullResponse =
                s"HTTP/1.1 $response\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
              socket.getOutputStream.write(fullResponse.getBytes(StandardCharsets.US_ASCII))
              socket.getOutputStream.flush()
            }
            finally socket.close()
          }
        catch {
          case _: java.net.SocketException => // server closed
        }
    }
    thread.start()
    try f(s"http://127.0.0.1:${server.getLocalPort}")
    finally server.close()
  }

  val tests = Tests {
    test("fall back to GET if HEAD is rejected") {
      withServer { base =>
        def exists(path: String): Boolean =
          InMemoryRepository.exists(CacheUrl.url(base + path), false, None)
        assert(exists("/found"))
        assert(!exists("/missing"))
        assert(exists("/redirect/found"))
        assert(!exists("/redirect/missing"))
      }
    }
  }
}
