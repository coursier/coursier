package coursier.cache

import java.io.{BufferedReader, InputStreamReader, OutputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** A minimal HTTP server for the tests http4s cannot serve.
  *
  * Two things are needed for the resume tests and awkward to get out of a well-behaved server: a
  * response body cut short mid-flight, and byte ranges. Note that the body has to be cut short
  * *inside a chunk* - a response that announces a `Content-Length` and then sends fewer bytes is
  * accepted without complaint by `HttpURLConnection`, and never produces the partial download the
  * resume path needs.
  *
  * Requests are handled one at a time, on a single thread, which is all these tests need. As some
  * tests make the client drop a response midway, a connection failing must not stop that thread:
  * the errors are kept in `errors` instead, and attached to the failure of a test, if any, by
  * `withServer`.
  *
  * With `keepAlive`, a connection is kept open for further requests until the client closes it,
  * rather than closed after each response. Connections are still handled one at a time, so the
  * client has to send its requests one after the other, which is what a test checking whether
  * connections are reused does anyway.
  */
final class RawHttpServer(
  log: RequestLog,
  handler: RequestLog.Entry => RawHttpServer.Response,
  keepAlive: Boolean = false
) extends AutoCloseable {

  import RawHttpServer.Response

  private val server   = new ServerSocket(0, 50, InetAddress.getByName("localhost"))
  private val closed   = new AtomicBoolean(false)
  private val errors0  = new ConcurrentLinkedQueue[Throwable]
  private val accepted = new AtomicInteger
  @volatile private var current: Socket = null

  /** How many connections were accepted so far */
  def connections: Int = accepted.get()

  /** The errors that came up while handling connections, like clients hanging up early. */
  def errors: Seq[Throwable] = errors0.asScala.toVector

  def baseUrl: String = s"http://localhost:${server.getLocalPort}"

  private val acceptThread = {
    val t = new Thread("raw-http-server") {
      override def run(): Unit =
        while (!closed.get())
          try {
            val socket = server.accept()
            accepted.incrementAndGet()
            current = socket
            try handle(socket)
            catch {
              case NonFatal(e) => errors0.add(e)
            }
          }
          catch {
            case _: Exception if closed.get() => // shutting down
          }
    }
    t.setDaemon(true)
    t.start()
    t
  }

  private def handle(socket: Socket): Unit =
    try {
      val reader = new BufferedReader(new InputStreamReader(socket.getInputStream, US_ASCII))
      var more   = true
      while (more) {
        val requestLine = reader.readLine()
        if (requestLine == null)
          more = false
        else {
          val parts  = requestLine.split(" ")
          val method = parts(0)
          val path   = if (parts.length > 1) parts(1) else "/"

          var headers = Map.empty[String, String]
          var line    = reader.readLine()
          while (line != null && line.nonEmpty) {
            val idx = line.indexOf(':')
            if (idx > 0)
              headers += (line.take(idx).trim -> line.drop(idx + 1).trim)
            line = reader.readLine()
          }

          val entry = RequestLog.Entry(method, path, headers)
          log.record(method, path, headers)

          write(socket.getOutputStream, method, handler(entry))

          if (!keepAlive) {
            more = false
            // Ends the response with a FIN rather than a reset, which closing the socket alone can
            // send if some input is left unread. On Windows, this throws if the client already hung
            // up, which is fine: there is no one left to send anything to.
            try socket.shutdownOutput()
            catch {
              case NonFatal(e) => errors0.add(e)
            }
          }
        }
      }
    }
    finally socket.close()

  private def write(out: OutputStream, method: String, response: Response): Unit = {

    val head = new StringBuilder
    head.append(response.statusLine).append("\r\n")
    for ((k, v) <- response.headers)
      head.append(k).append(": ").append(v).append("\r\n")
    if (!keepAlive)
      head.append("Connection: close\r\n")
    head.append("\r\n")
    out.write(head.result().getBytes(US_ASCII))

    for (delay <- response.bodyDelay) {
      out.flush()
      Thread.sleep(delay.toMillis)
    }

    if (method != "HEAD") {
      val len = response.bodyBytesToSend.getOrElse(response.body.length)
      if (response.chunked) {
        out.write(s"${len.toHexString}\r\n".getBytes(US_ASCII))
        out.write(response.body, 0, len)
        if (response.bodyBytesToSend.isEmpty)
          out.write("\r\n0\r\n\r\n".getBytes(US_ASCII))
        // otherwise: no chunk terminator, the connection just goes away mid-chunk
      }
      else
        out.write(response.body, 0, len)
    }

    out.flush()
  }

  def close(): Unit = {
    closed.set(true)
    server.close()
    // with keepAlive, the accept thread may be waiting for the next request of a client that is
    // done with us
    for (socket <- Option(current))
      socket.close()
    acceptThread.interrupt()
  }
}

object RawHttpServer {

  final case class Response(
    statusLine: String,
    headers: Seq[(String, String)],
    body: Array[Byte] = Array.emptyByteArray,
    /** Fewer bytes than `body` holds: the response is cut short after that many. */
    bodyBytesToSend: Option[Int] = None,
    chunked: Boolean = false,
    /** How long to wait between sending the headers and sending the body. */
    bodyDelay: Option[FiniteDuration] = None
  )

  def ok(body: Array[Byte]): Response =
    Response(
      "HTTP/1.1 200 OK",
      Seq("Content-Length" -> body.length.toString),
      body
    )

  /** Announces the full length, then hangs up early.
    *
    * `HttpURLConnection` reports this as a clean end of stream, not as an error.
    */
  def truncatedFixedLength(body: Array[Byte], sendBytes: Int): Response =
    Response(
      "HTTP/1.1 200 OK",
      Seq("Content-Length" -> body.length.toString),
      body,
      bodyBytesToSend = Some(sendBytes)
    )

  /** Hangs up in the middle of a chunk, which the client reports as a premature EOF. */
  def truncatedChunked(body: Array[Byte], sendBytes: Int): Response =
    Response(
      "HTTP/1.1 200 OK",
      Seq("Transfer-Encoding" -> "chunked"),
      body,
      bodyBytesToSend = Some(sendBytes),
      chunked = true
    )

  def partialContent(body: Array[Byte], from: Int): Response =
    Response(
      "HTTP/1.1 206 Partial Content",
      Seq(
        "Content-Length" -> (body.length - from).toString,
        "Content-Range"  -> s"bytes $from-${body.length - 1}/${body.length}"
      ),
      body.drop(from)
    )

  def notFound: Response =
    Response("HTTP/1.1 404 Not Found", Seq("Content-Length" -> "0"))

  private val rangeStartRegex = "bytes=([0-9]+)-.*".r

  /** The first byte a `Range` header asks for, if any. */
  def rangeStart(entry: RequestLog.Entry): Option[Int] =
    entry.range.collect {
      case rangeStartRegex(from) => from.toInt
    }

  def withServer[T](
    log: RequestLog
  )(
    handler: RequestLog.Entry => Response
  )(
    f: String => T
  ): T =
    withRunningServer(log)(handler)(server => f(server.baseUrl))

  /** Like [[withServer]], but hands `f` the server itself, to look at its
    * [[RawHttpServer.connections]] say
    */
  def withRunningServer[T](
    log: RequestLog,
    keepAlive: Boolean = false
  )(
    handler: RequestLog.Entry => Response
  )(
    f: RawHttpServer => T
  ): T = {
    val server = new RawHttpServer(log, handler, keepAlive)
    try f(server)
    catch {
      case NonFatal(e) =>
        for (err <- server.errors)
          e.addSuppressed(err)
        throw e
    }
    finally server.close()
  }
}
