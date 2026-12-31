package coursier.cache.net

import java.io.{BufferedReader, IOException, InputStreamReader}
import java.net.{
  InetAddress,
  MalformedURLException,
  ProtocolException,
  ServerSocket,
  SocketTimeoutException
}
import java.nio.charset.StandardCharsets.{US_ASCII, UTF_8}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters._
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe.{Zone, toCWideStringUTF16LE}
import scala.scalanative.unsigned._

import coursier.cache.{CachePolicy, FileCache, RawHttpServer, RequestLog, TestUtil}
import coursier.cache.internal.FileUtil
import coursier.util.{Artifact, Task}
import utest._

object HttpConnectionTests extends TestSuite {

  private def unlessWine(f: => Unit): Unit =
    if (!TestUtil.underWine) f

  // Windows doesn't fire WinHTTP timeouts of a few tens of milliseconds in time (seen on CI, a
  // 50 ms read timeout let a response sent after 400 ms through), so these leave ample margin
  private val readTimeoutMs = 200
  private val slowServerMs  = 2000L

  val tests = Tests {

    test("timeouts") {
      test("read timeout throws SocketTimeoutException") {
        val log = new RequestLog
        RawHttpServer.withServer(log) { _ =>
          Thread.sleep(slowServerMs)
          RawHttpServer.ok("too late")
        } { baseUrl =>
          val conn = URL(s"$baseUrl/slow").openConnection()
          conn.setConnectTimeout(1000)
          conn.setReadTimeout(readTimeoutMs)
          try
            assertThrows[SocketTimeoutException] {
              conn.getInputStream
            }
          finally
            conn match {
              case h: HttpURLConnection => h.disconnect()
              case _                    =>
            }
        }
      }

      test("FileCache retries a read timeout on plain HTTP") {
        val log      = new RequestLog
        val attempts = new AtomicInteger(0)
        RawHttpServer.withServer(log) { _ =>
          if (attempts.incrementAndGet() == 1)
            Thread.sleep(slowServerMs)
          RawHttpServer.ok("hello after retry")
        } { baseUrl =>
          TestUtil.withTmpDir { dir =>
            val cache = FileCache[Task]((dir / "cache").toIO).copy(
              checksums = Nil,
              cachePolicies = Seq(CachePolicy.FetchMissing),
              // on Windows, the read timeout runs from the start of the request, with the connect
              // timeout added to it (see WinHttpConnection.send)
              connectTimeout = Some(1.second),
              readTimeout = Some(readTimeoutMs.millis),
              retry = 2
            )
            val res = cache
              .file(Artifact(s"$baseUrl/flaky.txt")).run
              .unsafeRun(wrapExceptions = true)(cache.ec)
            val f = res.fold(e => throw new Exception(e.describe), identity)
            assert(os.read(os.Path(f)) == "hello after retry")
            assert(attempts.get() == 2)
          }
        }
      }

      test("the WinHTTP watchdog closes the handle once, unless finished in time") {
        // only linked on Windows, where the winhttp symbols exist
        if (LinktimeInfo.isWindows) {
          def newHandle() = {
            val h = Zone.acquire { implicit z =>
              winhttp.WinHttpOpen(
                toCWideStringUTF16LE("coursier-tests"),
                WinHttpConstants.WINHTTP_ACCESS_TYPE_NO_PROXY.toUInt,
                null,
                null,
                0.toUInt
              )
            }
            assert(h != null)
            h
          }

          val handle   = newHandle()
          val finished = WinHttpConnection.Watchdog.start(handle, 60000L, "finished")
          assert(finished.finish())
          assert(!finished.timedOut)
          assert(finished.finish())
          // still open, so ours to close
          assert(winhttp.WinHttpCloseHandle(handle) != 0)

          val expired = WinHttpConnection.Watchdog.start(newHandle(), 20L, "expired")
          var waited  = 0
          while (!expired.timedOut && waited < 5000) {
            Thread.sleep(10L)
            waited += 10
          }
          assert(expired.timedOut)
          assert(!expired.finish())
        }
      }

      test("checkBounds rejects null and out-of-range slices") {
        val buf = new Array[Byte](4)
        assertThrows[NullPointerException](HttpConnection.checkBounds(null, 0, 0))
        assertThrows[IndexOutOfBoundsException](HttpConnection.checkBounds(buf, -1, 1))
        assertThrows[IndexOutOfBoundsException](HttpConnection.checkBounds(buf, 0, -1))
        assertThrows[IndexOutOfBoundsException](HttpConnection.checkBounds(buf, 3, 2))
        assertThrows[IndexOutOfBoundsException](HttpConnection.checkBounds(buf, 5, 0))
        HttpConnection.checkBounds(buf, 4, 0)
        HttpConnection.checkBounds(buf, 0, 4)
      }
    }

    test("URL and HttpConnection") {
      test("user info of file URLs with unencoded paths") {
        assert(URL("file:/tmp/my repo").getUserInfo == null)
        assert(URL("https://user:pass@example.com/a").getUserInfo == "user:pass")
      }

      test("IPv6 hosts get brackets") {
        val expected = URL("http://[::1]:8080/repo")
        assert(new URL("http", "::1", 8080, "/repo") == expected)
        assert(new URL("http", "[::1]", 8080, "/repo") == expected)
        assert(new URL("http", "example.com", -1, "/repo") == URL("http://example.com/repo"))
      }

      test("no authority without a host") {
        // like java.net.URL
        assert(new URL("file", null, -1, "/tmp/foo").toString == "file:/tmp/foo")
        assert(new URL("file", "", -1, "/tmp/foo").toString == "file:/tmp/foo")
      }

      test("URL.apply validates http/https URI syntax eagerly") {
        assertThrows[MalformedURLException] {
          URL("http://[broken")
        }
        assertThrows[MalformedURLException] {
          URL("https://example.com/a b")
        }
      }

      test("sends request bodies") {
        def post(baseUrl: String, body: String): String = {
          val conn = URL(s"$baseUrl/post").openConnection().asInstanceOf[HttpURLConnection]
          try {
            conn.setRequestMethod("POST")
            conn.setDoOutput(true)
            conn.setRequestProperty("Content-Type", "text/plain")
            conn.getOutputStream.write(body.getBytes(UTF_8))
            conn.getOutputStream.close()
            assert(conn.getResponseCode == 200)
            new String(FileUtil.readFully(conn.getInputStream), UTF_8)
          }
          finally conn.disconnect()
        }

        // libcurl asks for a "100 Continue" by default before sending bodies larger than 1 MB
        val bodies = Seq("", "héllo", "0123456789" * 200000)
        val log    = new RequestLog
        RawHttpServer.withRunningServer(log, keepAlive = true) { entry =>
          RawHttpServer.ok(entry.body)
        } { server =>
          for (body <- bodies) {
            val sameBody = post(server.baseUrl, body) == body
            assert(sameBody)
          }
        }
        assert(log.methods == bodies.map(_ => "POST"))
        assert(log.entries.forall(_.header("Content-Type").contains("text/plain")))
        val contentLengths = log.entries.map(_.header("Content-Length"))
        assert(contentLengths == bodies.map(b => Some(b.getBytes(UTF_8).length.toString)))
        assert(log.entries.forall(_.header("Expect").isEmpty))
      }

      test("getOutputStream needs setDoOutput(true)") {
        val conn = URL("http://localhost/post").openConnection().asInstanceOf[HttpURLConnection]
        assertThrows[ProtocolException](conn.getOutputStream)
      }

      test("skips 1xx interim responses before the final response") {
        // Wine's WinHTTP differs from Windows' there
        unlessWine {
          val server = new ServerSocket(0, 1, InetAddress.getByName("localhost"))
          val t = new Thread("interim-1xx-server") {
            override def run(): Unit = {
              val socket = server.accept()
              try {
                val reader =
                  new BufferedReader(new InputStreamReader(socket.getInputStream, US_ASCII))
                var line = reader.readLine()
                while (line != null && line.nonEmpty)
                  line = reader.readLine()
                val resp =
                  "HTTP/1.1 103 Early Hints\r\n" +
                    "Link: </pre>; rel=preload\r\n" +
                    "\r\n" +
                    "HTTP/1.1 100 Continue\r\n" +
                    "\r\n" +
                    "HTTP/1.1 200 OK\r\n" +
                    "Content-Length: 2\r\n" +
                    "X-Final: yes\r\n" +
                    "\r\n" +
                    "ok"
                socket.getOutputStream.write(resp.getBytes(US_ASCII))
                socket.getOutputStream.flush()
              }
              finally socket.close()
            }
          }
          t.setDaemon(true)
          t.start()
          try {
            val conn = URL(s"http://localhost:${server.getLocalPort}/hinted")
              .openConnection()
              .asInstanceOf[HttpURLConnection]
            try {
              assert(conn.getResponseCode == 200)
              assert(conn.getHeaderField("X-Final") == "yes")
              assert(conn.getHeaderField("Link") == null)
              assert(new String(FileUtil.readFully(conn.getInputStream), US_ASCII) == "ok")
            }
            finally conn.disconnect()
          }
          finally {
            t.join(2000L)
            server.close()
          }
        }
      }

      test(
        "deduplicates request properties case-insensitively, and lets them override Host/Connection"
      ) {
        val received = scala.collection.mutable.ArrayBuffer.empty[String]
        val server   = new ServerSocket(0, 1, InetAddress.getByName("localhost"))
        val t = new Thread("header-check-server") {
          override def run(): Unit = {
            val socket = server.accept()
            try {
              val reader =
                new BufferedReader(new InputStreamReader(socket.getInputStream, US_ASCII))
              var line = reader.readLine()
              while (line != null && line.nonEmpty) {
                received += line
                line = reader.readLine()
              }
              val resp = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
              socket.getOutputStream.write(resp.getBytes(US_ASCII))
              socket.getOutputStream.flush()
            }
            finally socket.close()
          }
        }
        t.setDaemon(true)
        t.start()
        try {
          val conn = URL(s"http://localhost:${server.getLocalPort}/headers")
            .openConnection()
            .asInstanceOf[HttpURLConnection]
          conn.setRequestProperty("User-Agent", "first")
          conn.setRequestProperty("user-agent", "second")
          conn.setRequestProperty("Host", "custom.example")
          conn.setRequestProperty("Connection", "keep-alive")
          assert(conn.getRequestProperty("USER-AGENT") == "second")
          try
            assert(conn.getResponseCode == 200)
          finally conn.disconnect()
        }
        finally {
          t.join(2000L)
          server.close()
        }
        val headers = received.drop(1).toVector
        assert(headers.count(_.toLowerCase.startsWith("user-agent:")) == 1)
        // header names are case-insensitive, and WinHTTP sends this one as "User-Agent"
        assert(headers.exists(_.equalsIgnoreCase("user-agent: second")))
        assert(headers.count(_.toLowerCase.startsWith("host:")) == 1)
        assert(headers.exists(_ == "Host: custom.example"))
        assert(headers.count(_.toLowerCase.startsWith("connection:")) == 1)
      }

      test("sends CONNECT with Proxy-Authorization and fails cleanly when proxy refuses") {
        // Wine's WinHTTP differs from Windows' there
        unlessWine {
          // the request lines and headers of each connection the client made: on a 407, WinHTTP
          // sends a second CONNECT, with the credentials of the Proxy-Authorization header, on a
          // new connection, which a server answering only one would leave hanging
          val connections = new ConcurrentLinkedQueue[Vector[String]]
          val server      = new ServerSocket(0, 10, InetAddress.getByName("localhost"))
          val t = new Thread("proxy-connect-refuse") {
            override def run(): Unit =
              try
                while (!server.isClosed) {
                  val socket = server.accept()
                  try {
                    val reader =
                      new BufferedReader(new InputStreamReader(socket.getInputStream, US_ASCII))
                    val received = Vector.newBuilder[String]
                    var line     = reader.readLine()
                    while (line != null && line.nonEmpty) {
                      received += line
                      line = reader.readLine()
                    }
                    connections.add(received.result())
                    val resp = "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                      "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream.write(resp.getBytes(US_ASCII))
                    socket.getOutputStream.flush()
                  }
                  finally socket.close()
                }
              catch {
                case _: IOException if server.isClosed => // closed by the test
              }
          }
          t.setDaemon(true)
          t.start()
          try {
            val proxy = Proxy("localhost", server.getLocalPort)
            val conn = URL("https://example.org:8443/path/to/file.jar")
              .openConnection(proxy)
              .asInstanceOf[HttpURLConnection]
            conn.setRequestProperty("Proxy-Authorization", "Basic dXNlcjpwYXNz")
            val ex =
              try {
                conn.getResponseCode
                sys.error("Expected CONNECT failure")
              }
              catch {
                case e: IOException => e
              }
              finally conn.disconnect()
            assert(ex.getMessage.contains("407 Proxy Authentication Required"))
          }
          finally {
            server.close()
            t.join(2000L)
          }
          val received = connections.asScala.toVector
          assert(received.nonEmpty)
          assert(received.forall(_.headOption.contains("CONNECT example.org:8443 HTTP/1.1")))
          assert(received.forall(_.contains("Host: example.org:8443")))
          assert(received.exists(_.contains("Proxy-Authorization: Basic dXNlcjpwYXNz")))
        }
      }
    }

  }
}
