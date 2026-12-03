package coursier.cache

import utest._

import java.io.ByteArrayOutputStream
import java.net.{HttpURLConnection, Socket, URL}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CountDownLatch, TimeUnit}

object RawHttpServerTests extends TestSuite {

  val tests = Tests {

    // the server used to stop answering after a client reset a connection
    // (FileCacheResumeTests hanging on Windows CI, where shutdownOutput throws then)
    test("keeps answering after a client resets a connection") {

      val body         = "hello".getBytes(StandardCharsets.UTF_8)
      val clientGone   = new CountDownLatch(1)
      val log          = new RequestLog
      var firstHandled = false

      RawHttpServer.withServer(log) { _ =>
        if (!firstHandled) {
          firstHandled = true
          // only answer once the client is gone, so that writing the response fails
          clientGone.await(10L, TimeUnit.SECONDS)
          Thread.sleep(100L)
        }
        RawHttpServer.ok(body)
      } { baseUrl =>

        val port   = new URL(baseUrl).getPort
        val socket = new Socket("localhost", port)
        socket.getOutputStream.write(
          "GET /first HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
        )
        socket.getOutputStream.flush()
        while (log.entries.isEmpty)
          Thread.sleep(10L)
        socket.setSoLinger(true, 0) // close with a reset rather than a FIN
        socket.close()
        clientGone.countDown()

        val conn = new URL(s"$baseUrl/second").openConnection().asInstanceOf[HttpURLConnection]
        conn.setConnectTimeout(10000)
        conn.setReadTimeout(10000)
        try {
          assert(conn.getResponseCode == 200)
          val received = {
            val is  = conn.getInputStream
            val out = new ByteArrayOutputStream
            val buf = new Array[Byte](1024)
            var n   = is.read(buf)
            while (n >= 0) {
              out.write(buf, 0, n)
              n = is.read(buf)
            }
            out.toByteArray
          }
          assert(java.util.Arrays.equals(received, body))
        }
        finally conn.disconnect()

        assert(log.methodsAndPaths == List(("GET", "/first"), ("GET", "/second")))
      }
    }
  }
}
