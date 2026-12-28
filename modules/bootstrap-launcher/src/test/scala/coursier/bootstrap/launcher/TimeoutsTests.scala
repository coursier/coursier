package coursier.bootstrap.launcher

import java.net.{InetAddress, ServerSocket, SocketTimeoutException, URL}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections

import utest._

object TimeoutsTests extends TestSuite {

  val tests = Tests {

    test("parse") {
      def check(input: String, expected: Option[Int]): Unit = {
        val res = Option(Timeouts.parseMs(input)).map(_.intValue)
        assert(res == expected)
      }

      test("durations") {
        check("30 s", Some(30000))
        check("30s", Some(30000))
        check(" 1 min ", Some(60000))
        check("2 minutes", Some(120000))
        check("1.5 seconds", Some(1500))
        check("500 millis", Some(500))
        check("1 h", Some(3600000))
      }
      test("no timeout") {
        check("0", Some(0))
        check("0 s", Some(0))
        check("Inf", Some(0))
      }
      test("bounds") {
        check("1 ns", Some(1))
        check("1000 days", Some(Int.MaxValue))
      }
      test("invalid") {
        check(null, None)
        check("", None)
        check("30", None)
        check("30 foos", None)
        check("foo", None)
      }
    }

    test("precedence") {
      assert(Timeouts.timeoutMs("1 s", "2 s", 3) == 1000)
      assert(Timeouts.timeoutMs(null, "2 s", 3) == 2000)
      assert(Timeouts.timeoutMs("foo", "2 s", 3) == 2000)
      assert(Timeouts.timeoutMs(null, null, 3) == 3)
      assert(Timeouts.timeoutMs("0", "2 s", 3) == 0)
    }

    test("a stalled response is an error") {
      // sends the start of a response, then keeps the connection open
      val server = new ServerSocket(0, 50, InetAddress.getByName("localhost"))
      val thread = new Thread("stalling-server") {
        setDaemon(true)
        override def run(): Unit = {
          val socket = server.accept()
          socket.getInputStream.read()
          socket.getOutputStream.write(
            "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nfoo".getBytes(StandardCharsets.UTF_8)
          )
          socket.getOutputStream.flush()
          // blocks until the client hangs up
          try while (socket.getInputStream.read() >= 0) {}
          finally socket.close()
        }
      }
      thread.start()

      val dir  = Files.createTempDirectory("coursier-timeouts-tests-")
      val dest = dir.resolve("foo.jar")
      val tmp  = dir.resolve(".foo.jar.part")
      try {
        val download = new Download(1, dir.toFile, Collections.emptyList(), 10000, 200)
        // calling this directly, as getLocalURLs exits the JVM upon errors
        assertThrows[SocketTimeoutException] {
          download.doDownload(
            new URL(s"http://localhost:${server.getLocalPort}/foo.jar"),
            null,
            tmp.toFile,
            dest.toFile
          )
        }
        assert(!Files.exists(dest))
      }
      finally {
        server.close()
        Files.deleteIfExists(tmp)
        Files.deleteIfExists(dest)
        Files.deleteIfExists(dir)
      }
    }
  }
}
