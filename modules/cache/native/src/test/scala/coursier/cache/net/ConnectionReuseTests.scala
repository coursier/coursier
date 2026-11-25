package coursier.cache.net

import java.io.{BufferedInputStream, InputStream, OutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.jdk.CollectionConverters._

import coursier.cache.internal.FileUtil
import utest._

object ConnectionReuseTests extends TestSuite {

  /** An HTTP/1.1 server keeping connections alive, that counts the connections it accepts */
  private final class KeepAliveServer(handler: String => (Int, Array[Byte])) extends AutoCloseable {
    private val server  = new ServerSocket(0, 50, InetAddress.getByName("localhost"))
    private val closed  = new AtomicBoolean(false)
    private val sockets = new ConcurrentLinkedQueue[Socket]
    val accepted        = new AtomicInteger(0)
    val requests        = new AtomicInteger(0)

    def baseUrl: String = s"http://localhost:${server.getLocalPort}"

    private val acceptThread = new Thread("keep-alive-server") {
      override def run(): Unit =
        while (!closed.get())
          try {
            val socket = server.accept()
            accepted.incrementAndGet()
            sockets.add(socket)
            val t = new Thread("keep-alive-connection") {
              override def run(): Unit = serve(socket)
            }
            t.setDaemon(true)
            t.start()
          }
          catch {
            case _: java.io.IOException =>
          }
    }
    acceptThread.setDaemon(true)
    acceptThread.start()

    private def readLine(in: InputStream): String = {
      val b = new StringBuilder
      var c = in.read()
      if (c < 0) null
      else {
        while (c >= 0 && c != '\n') {
          if (c != '\r') b.append(c.toChar)
          c = in.read()
        }
        b.result()
      }
    }

    private def serve(socket: Socket): Unit =
      try {
        val in                = new BufferedInputStream(socket.getInputStream)
        val out: OutputStream = socket.getOutputStream
        var requestLine       = readLine(in)
        while (requestLine != null && requestLine.nonEmpty) {
          var line = readLine(in)
          while (line != null && line.nonEmpty)
            line = readLine(in)
          requests.incrementAndGet()
          val parts          = requestLine.split(" ")
          val (status, body) = handler(parts(1))
          val head =
            s"HTTP/1.1 $status X\r\nContent-Length: ${body.length}\r\n\r\n"
          out.write(head.getBytes(US_ASCII))
          if (parts(0) != "HEAD")
            out.write(body)
          out.flush()
          requestLine = readLine(in)
        }
      }
      catch {
        case _: java.io.IOException =>
      }
      finally socket.close()

    def close(): Unit =
      if (closed.compareAndSet(false, true)) {
        server.close()
        for (s <- sockets.asScala)
          s.close()
      }
  }

  private def withServer[T](handler: String => (Int, Array[Byte]))(f: KeepAliveServer => T): T = {
    val server = new KeepAliveServer(handler)
    try f(server)
    finally server.close()
  }

  private def get(url: String): (Int, Array[Byte]) = {
    val conn = URL(url).openConnection().asInstanceOf[HttpURLConnection]
    try {
      val code = conn.getResponseCode
      val in   = if (code >= 400) conn.getErrorStream else conn.getInputStream
      val body =
        try FileUtil.readFully(in)
        finally in.close()
      (code, body)
    }
    finally conn.disconnect()
  }

  private def bytes(s: String) = s.getBytes(US_ASCII)

  val tests = Tests {

    test("sequential requests re-use the same connection") {
      withServer(path => (200, bytes(s"content of $path"))) { server =>
        for (i <- 1 to 5) {
          val (code, body) = get(s"${server.baseUrl}/file-$i")
          assert(code == 200)
          assert(new String(body, US_ASCII) == s"content of /file-$i")
        }
        assert(server.requests.get() == 5)
        assert(server.accepted.get() == 1)
      }
    }

    test("a 404 read to its end leaves the connection re-usable") {
      withServer { path =>
        if (path.startsWith("/missing")) (404, bytes("not found"))
        else (200, bytes("here"))
      } { server =>
        val (code0, body0) = get(s"${server.baseUrl}/missing")
        assert(code0 == 404)
        assert(new String(body0, US_ASCII) == "not found")
        val (code1, body1) = get(s"${server.baseUrl}/present")
        assert(code1 == 200)
        assert(new String(body1, US_ASCII) == "here")
        assert(server.accepted.get() == 1)
      }
    }

    test("closing a body before its end drops the connection") {
      val big = Array.fill[Byte](4 * 1024 * 1024)('a'.toByte)
      withServer(path => if (path == "/big") (200, big) else (200, bytes("small"))) { server =>
        val conn = URL(s"${server.baseUrl}/big").openConnection()
        val in   = conn.getInputStream
        assert(in.read() == 'a'.toInt)
        in.close()
        val (code, body) = get(s"${server.baseUrl}/small")
        assert(code == 200)
        assert(new String(body, US_ASCII) == "small")
        assert(server.accepted.get() == 2)
      }
    }

    test("a large body read slowly comes in whole") {
      val big = Array.tabulate[Byte](3 * 1024 * 1024 + 17)(i => (i % 251).toByte)
      withServer(_ => (200, big)) { server =>
        val conn  = URL(s"${server.baseUrl}/big").openConnection()
        val in    = conn.getInputStream
        val out   = new java.io.ByteArrayOutputStream
        val buf   = new Array[Byte](1000)
        var n     = in.read(buf)
        var reads = 0
        while (n >= 0) {
          out.write(buf, 0, n)
          reads += 1
          // let libcurl fill its buffer, and pause the transfer, now and then
          if (reads % 500 == 0) Thread.sleep(20L)
          n = in.read(buf)
        }
        in.close()
        assert(java.util.Arrays.equals(out.toByteArray, big))
      }
    }

    test("concurrent requests") {
      withServer(path => (200, bytes(s"content of $path"))) { server =>
        val failures = new ConcurrentLinkedQueue[String]
        val threads = (1 to 8).map { t =>
          new Thread(s"client-$t") {
            override def run(): Unit =
              for (i <- 1 to 10) {
                val path = s"/t$t/f$i"
                val res =
                  try get(s"${server.baseUrl}$path")
                  catch { case e: Throwable => (-1, bytes(e.toString)) }
                if (res._1 != 200 || new String(res._2, US_ASCII) != s"content of $path")
                  failures.add(s"$path: ${res._1} ${new String(res._2, US_ASCII)}")
              }
          }
        }
        threads.foreach(_.start())
        threads.foreach(_.join(60000L))
        assert(failures.isEmpty)
        assert(server.requests.get() == 80)
        // connections were re-used: far fewer than requests
        assert(server.accepted.get() <= 16)
      }
    }
  }
}
