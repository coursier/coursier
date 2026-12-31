package coursier.cache.net

import java.io.{InputStream, OutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.US_ASCII

import scala.scalanative.meta.LinktimeInfo

import coursier.cache.internal.FileUtil
import utest._

/** TLS checks against a local OpenSSL server
  *
  * Linux only, as the server is: elsewhere, `HttpsSmokeTests` checks TLS against Maven Central.
  */
object TlsTests extends TestSuite {

  private def pipe(in: InputStream, out: OutputStream): Thread = {
    val t = new Thread("proxy-tunnel-pipe") {
      override def run(): Unit = {
        val buf = new Array[Byte](4096)
        try {
          var n = in.read(buf)
          while (n >= 0) {
            out.write(buf, 0, n)
            out.flush()
            n = in.read(buf)
          }
        }
        catch {
          case _: Throwable =>
        }
        finally
          try out.close()
          catch { case _: Throwable => }
      }
    }
    t.setDaemon(true)
    t.start()
    t
  }

  val tests =
    // a link-time condition, so that LocalTlsServer and libssl aren't even linked elsewhere
    if (LinktimeInfo.isLinux) linuxTests
    else Tests {}

  private def linuxTests = Tests {

    test("offline TLS handshake and GET against localhost") {
      LocalTlsServer.withServer()(_ => LocalTlsServer.ok("hello-tls")) { server =>
        val conn = HttpConnection(
          URL(s"https://localhost:${server.port}/artifact.jar"),
          proxyOpt = None,
          caFileOpt = Some(server.certFile)
        )
        try {
          assert(conn.getResponseCode == 200)
          assert(new String(FileUtil.readFully(conn.getInputStream), US_ASCII) == "hello-tls")
        }
        finally conn.disconnect()
      }
    }

    test("IP-literal TLS verification against IP SAN") {
      LocalTlsServer.withServer(san = "IP:127.0.0.1")(_ => LocalTlsServer.ok("hello-ip")) {
        server =>
          val conn = HttpConnection(
            URL(s"https://127.0.0.1:${server.port}/ip.jar"),
            proxyOpt = None,
            caFileOpt = Some(server.certFile)
          )
          try {
            assert(conn.getResponseCode == 200)
            assert(new String(FileUtil.readFully(conn.getInputStream), US_ASCII) == "hello-ip")
          }
          finally conn.disconnect()
      }
    }

    test("rejects untrusted CA certificate") {
      LocalTlsServer.withServer()(_ => LocalTlsServer.ok("secret")) { server =>
        val conn = HttpConnection(
          URL(s"https://localhost:${server.port}/untrusted"),
          proxyOpt = None,
          caFileOpt = None
        )
        try
          assertThrows[SSLHandshakeException] {
            conn.getResponseCode
          }
        finally conn.disconnect()
      }
    }

    test("rejects certificate hostname mismatch even when CA is trusted") {
      LocalTlsServer.withServer(san = "DNS:other.example")(_ => LocalTlsServer.ok("wrong-host")) {
        server =>
          val conn = HttpConnection(
            URL(s"https://localhost:${server.port}/mismatch"),
            proxyOpt = None,
            caFileOpt = Some(server.certFile)
          )
          try
            assertThrows[SSLHandshakeException] {
              conn.getResponseCode
            }
          finally conn.disconnect()
      }
    }

    test("rejects unclean TLS EOF without close_notify as SSLException") {
      LocalTlsServer.withServer()(_ => LocalTlsServer.abruptCloseBody("truncated")) { server =>
        val conn = HttpConnection(
          URL(s"https://localhost:${server.port}/abrupt"),
          proxyOpt = None,
          caFileOpt = Some(server.certFile)
        )
        try {
          val ex = assertThrows[SSLException] {
            FileUtil.readFully(conn.getInputStream)
          }
          assert(!ex.isInstanceOf[SSLHandshakeException])
        }
        finally conn.disconnect()
      }
    }

    test("tunnels HTTPS through an HTTP CONNECT proxy without leaking Proxy-Authorization") {
      var originRequestLines = Seq.empty[String]
      var proxyRequestLines  = Seq.empty[String]

      LocalTlsServer.withServer(san = "IP:127.0.0.1") { req =>
        originRequestLines = req
        LocalTlsServer.ok("through-proxy")
      } { tlsServer =>
        val proxyServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val proxyThread = new Thread("connect-proxy") {
          override def run(): Unit = {
            val client = proxyServer.accept()
            try {
              // Read CONNECT request unbuffered so no TLS ClientHello bytes are consumed
              val rawIn  = client.getInputStream
              val lines  = scala.collection.mutable.ArrayBuffer.empty[String]
              val lineSb = new StringBuilder
              var done   = false
              while (!done) {
                val c = rawIn.read()
                if (c < 0) done = true
                else if (c == '\n') {
                  val l = lineSb.result().stripSuffix("\r")
                  lineSb.clear()
                  if (l.isEmpty) done = true
                  else lines += l
                }
                else lineSb.append(c.toChar)
              }
              proxyRequestLines = lines.toVector

              val target   = proxyRequestLines.head.split(" ")(1)
              val colon    = target.lastIndexOf(':')
              val tHost    = target.substring(0, colon)
              val tPort    = target.substring(colon + 1).toInt
              val upstream = new Socket(tHost, tPort)
              try {
                client.getOutputStream.write(
                  "HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(US_ASCII)
                )
                client.getOutputStream.flush()
                val t1 = pipe(rawIn, upstream.getOutputStream)
                val t2 = pipe(upstream.getInputStream, client.getOutputStream)
                t1.join(5000L)
                t2.join(5000L)
              }
              finally upstream.close()
            }
            finally client.close()
          }
        }
        proxyThread.setDaemon(true)
        proxyThread.start()

        try {
          val proxy = Proxy("127.0.0.1", proxyServer.getLocalPort)
          val conn = HttpConnection(
            URL(s"https://127.0.0.1:${tlsServer.port}/dir/item.jar?v=1"),
            proxyOpt = Some(proxy),
            caFileOpt = Some(tlsServer.certFile)
          )
          conn.setRequestProperty("Proxy-Authorization", "Basic c2VjcmV0")
          conn.setRequestProperty("X-Origin", "yes")
          try {
            assert(conn.getResponseCode == 200)
            assert(new String(FileUtil.readFully(conn.getInputStream), US_ASCII) == "through-proxy")
          }
          finally conn.disconnect()
        }
        finally {
          proxyThread.join(5000L)
          proxyServer.close()
        }

        assert(
          proxyRequestLines.headOption.contains(s"CONNECT 127.0.0.1:${tlsServer.port} HTTP/1.1")
        )
        assert(proxyRequestLines.contains("Proxy-Authorization: Basic c2VjcmV0"))
        assert(originRequestLines.headOption.contains("GET /dir/item.jar?v=1 HTTP/1.1"))
        assert(originRequestLines.contains("X-Origin: yes"))
        assert(!originRequestLines.exists(_.toLowerCase.startsWith("proxy-authorization:")))
      }
    }

  }
}
