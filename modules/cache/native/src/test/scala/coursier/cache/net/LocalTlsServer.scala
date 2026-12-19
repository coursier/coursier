package coursier.cache.net

import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.atomic.AtomicBoolean

import scala.scalanative.posix.{errno => posixErrno, unistd}
import scala.scalanative.posix.arpa.inet
import scala.scalanative.posix.netinet.in
import scala.scalanative.posix.netinet.inOps._
import scala.scalanative.posix.sys.socket
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** The OpenSSL functions [[LocalTlsServer]] needs */
@extern
@link("ssl")
@link("crypto")
private[net] object opensslServer {
  type SSL       = Ptr[Byte]
  type SSL_CTX   = Ptr[Byte]
  type SSLMethod = Ptr[Byte]

  def TLS_server_method(): SSLMethod          = extern
  def SSL_CTX_new(method: SSLMethod): SSL_CTX = extern
  def SSL_CTX_free(ctx: SSL_CTX): Unit        = extern
  def SSL_CTX_use_certificate_file(
    ctx: SSL_CTX,
    file: CString,
    tpe: CInt
  ): CInt = extern
  def SSL_CTX_use_PrivateKey_file(
    ctx: SSL_CTX,
    file: CString,
    tpe: CInt
  ): CInt = extern
  def SSL_new(ctx: SSL_CTX): SSL                                  = extern
  def SSL_free(ssl: SSL): Unit                                    = extern
  def SSL_set_fd(ssl: SSL, fd: CInt): CInt                        = extern
  def SSL_accept(ssl: SSL): CInt                                  = extern
  def SSL_read(ssl: SSL, buf: Ptr[Byte], num: CInt): CInt         = extern
  def SSL_write(ssl: SSL, buf: Ptr[Byte], num: CInt): CInt        = extern
  def SSL_shutdown(ssl: SSL): CInt                                = extern
  def ERR_clear_error(): Unit                                     = extern
  def ERR_get_error(): CUnsignedLong                              = extern
  def ERR_error_string(e: CUnsignedLong, buf: Ptr[Byte]): CString = extern
}

/** Minimal offline TLS server backed by OpenSSL, to test the TLS side of [[CurlConnection]].
  *
  * Linux only: OpenSSL isn't part of macOS, and the server uses POSIX sockets.
  */
private[net] final class LocalTlsServer(
  san: String,
  handler: Seq[String] => LocalTlsServer.RawResponse
) extends AutoCloseable {

  private final val SSL_FILETYPE_PEM = 1

  private val tmpDir   = os.temp.dir(prefix = "coursier-tls-test")
  val certFile: String = (tmpDir / "cert.pem").toString
  private val keyFile  = (tmpDir / "key.pem").toString

  // Generate an ephemeral self-signed certificate with the requested Subject Alternative Names
  os.proc(
    "openssl",
    "req",
    "-x509",
    "-newkey",
    "rsa:2048",
    "-nodes",
    "-keyout",
    keyFile,
    "-out",
    certFile,
    "-days",
    "1",
    "-subj",
    "/CN=localhost",
    "-addext",
    s"subjectAltName=$san"
  ).call(stdout = os.Pipe, stderr = os.Pipe)

  private val sslCtx: opensslServer.SSL_CTX = {
    opensslServer.ERR_clear_error()
    val ctx = opensslServer.SSL_CTX_new(opensslServer.TLS_server_method())
    if (ctx == null)
      sys.error(s"SSL_CTX_new failed: ${LocalTlsServer.lastError()}")
    Zone.acquire { implicit z =>
      if (
        opensslServer.SSL_CTX_use_certificate_file(ctx, toCString(certFile), SSL_FILETYPE_PEM) != 1
      )
        sys.error(s"SSL_CTX_use_certificate_file failed: ${LocalTlsServer.lastError()}")
      if (opensslServer.SSL_CTX_use_PrivateKey_file(ctx, toCString(keyFile), SSL_FILETYPE_PEM) != 1)
        sys.error(s"SSL_CTX_use_PrivateKey_file failed: ${LocalTlsServer.lastError()}")
    }
    ctx
  }

  private val (listenFd: CInt, port0: Int) = Zone.acquire { implicit z =>
    val fd = socket.socket(socket.AF_INET, socket.SOCK_STREAM, 0)
    if (fd < 0)
      sys.error(s"socket() failed: errno=${posixErrno.errno}")
    val one = alloc[CInt]()
    !one = 1
    socket.setsockopt(
      fd,
      socket.SOL_SOCKET,
      socket.SO_REUSEADDR,
      one.asInstanceOf[Ptr[Byte]],
      sizeof[CInt].toUInt
    )
    val addr = alloc[in.sockaddr_in]()
    addr.sin_family = socket.AF_INET.toUShort
    addr.sin_port = 0.toUShort
    val sinAddr = alloc[in.in_addr]()
    inet.inet_pton(socket.AF_INET, toCString("127.0.0.1"), sinAddr.asInstanceOf[Ptr[Byte]])
    addr.sin_addr = !sinAddr
    if (
      socket.bind(
        fd,
        addr.asInstanceOf[Ptr[socket.sockaddr]],
        sizeof[in.sockaddr_in].toUInt
      ) != 0
    ) {
      unistd.close(fd)
      sys.error(s"bind() failed: errno=${posixErrno.errno}")
    }
    if (socket.listen(fd, 16) != 0) {
      unistd.close(fd)
      sys.error(s"listen() failed: errno=${posixErrno.errno}")
    }
    val bound    = alloc[in.sockaddr_in]()
    val boundLen = alloc[socket.socklen_t]()
    !boundLen = sizeof[in.sockaddr_in].toUInt
    if (
      socket.getsockname(
        fd,
        bound.asInstanceOf[Ptr[socket.sockaddr]],
        boundLen
      ) != 0
    ) {
      unistd.close(fd)
      sys.error(s"getsockname() failed: errno=${posixErrno.errno}")
    }
    (fd, inet.ntohs(bound.sin_port).toInt)
  }

  def port: Int = port0

  private val closed = new AtomicBoolean(false)

  private val acceptThread: Thread = {
    val t = new Thread("local-tls-server") {
      override def run(): Unit =
        while (!closed.get()) {
          val clientFd = socket.accept(listenFd, null, null)
          if (clientFd >= 0) {
            val worker = new Thread("local-tls-worker") {
              override def run(): Unit = handleClient(clientFd)
            }
            worker.setDaemon(true)
            worker.start()
          }
        }
    }
    t.setDaemon(true)
    t.start()
    t
  }

  private def handleClient(clientFd: CInt): Unit = {
    val ssl = opensslServer.SSL_new(sslCtx)
    if (ssl == null) {
      unistd.close(clientFd)
      ()
    }
    else {
      var abrupt = false
      try {
        opensslServer.SSL_set_fd(ssl, clientFd)
        if (opensslServer.SSL_accept(ssl) == 1) {
          val reqLines = readRequestLines(ssl)
          val resp     = handler(reqLines)
          abrupt = resp.abruptClose
          val bytes   = resp.bytes
          var written = 0
          while (written < bytes.length) {
            val ptr = bytes.asInstanceOf[scala.scalanative.runtime.ByteArray].at(written)
            val n   = opensslServer.SSL_write(ssl, ptr, bytes.length - written)
            if (n <= 0)
              written = bytes.length
            else
              written += n
          }
        }
      }
      finally {
        if (!abrupt)
          opensslServer.SSL_shutdown(ssl)
        opensslServer.SSL_free(ssl)
        unistd.close(clientFd)
        ()
      }
    }
  }

  private def readRequestLines(ssl: opensslServer.SSL): Seq[String] = {
    val buf  = new Array[Byte](4096)
    val acc  = new StringBuilder
    var done = false
    while (!done) {
      val ptr = buf.asInstanceOf[scala.scalanative.runtime.ByteArray].at(0)
      val n   = opensslServer.SSL_read(ssl, ptr, buf.length)
      if (n <= 0)
        done = true
      else {
        acc.append(new String(buf, 0, n, US_ASCII))
        if (acc.indexOf("\r\n\r\n") >= 0)
          done = true
      }
    }
    val raw  = acc.result()
    val end  = raw.indexOf("\r\n\r\n")
    val head = if (end >= 0) raw.substring(0, end) else raw
    head.split("\r\n").toVector
  }

  def close(): Unit =
    if (closed.compareAndSet(false, true)) {
      socket.shutdown(listenFd, socket.SHUT_RDWR)
      unistd.close(listenFd)
      acceptThread.join(1000L)
      opensslServer.SSL_CTX_free(sslCtx)
      os.remove.all(tmpDir)
    }
}

private[net] object LocalTlsServer {

  def lastError(): String = {
    val first = opensslServer.ERR_get_error()
    if (first == 0.toULong) "no OpenSSL error"
    else
      Zone.acquire { implicit z =>
        val buf = alloc[Byte](256)
        fromCString(opensslServer.ERR_error_string(first, buf))
      }
  }

  final case class RawResponse(bytes: Array[Byte], abruptClose: Boolean = false)

  def ok(body: String): RawResponse = {
    val bodyBytes = body.getBytes(US_ASCII)
    val raw =
      s"HTTP/1.1 200 OK\r\nContent-Length: ${bodyBytes.length}\r\nConnection: close\r\n\r\n" + body
    RawResponse(raw.getBytes(US_ASCII))
  }

  def abruptCloseBody(partialBody: String): RawResponse = {
    val raw = s"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n$partialBody"
    RawResponse(raw.getBytes(US_ASCII), abruptClose = true)
  }

  def withServer[T](
    san: String = "DNS:localhost,IP:127.0.0.1"
  )(
    handler: Seq[String] => RawResponse
  )(
    f: LocalTlsServer => T
  ): T = {
    val server = new LocalTlsServer(san, handler)
    try f(server)
    finally server.close()
  }
}
