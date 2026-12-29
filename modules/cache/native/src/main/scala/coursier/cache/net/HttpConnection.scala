package coursier.cache.net

import java.io.{ByteArrayOutputStream, IOException, InputStream, OutputStream}
import java.net.ProtocolException
import java.util.Locale

import scala.collection.mutable
import scala.scalanative.meta.LinktimeInfo

/** The `http` / `https` side of `URLConnection` on Scala Native.
  *
  * The protocol itself is left to the operating system's own HTTP stack:
  *   - libcurl on Linux and macOS (see [[CurlConnection]]),
  *   - WinHTTP on Windows (see [[WinHttpConnection]]).
  *
  * Both keep connections alive and re-use them across requests, and both do TLS against the system
  * trust store. Which one is used is decided at link time, so that a binary only links against the
  * library of its own platform.
  *
  * This class holds what both share, mirroring `HttpURLConnection`:
  *   - redirects are never followed - coursier follows them itself, so that credentials can be
  *     re-evaluated at each hop (see `CacheUrl.urlConnectionMaybePartial`);
  *   - `getInputStream` throws on a >= 400 response, and `getErrorStream` returns the body instead.
  *     The exception message is the one the JVM uses, which `Downloader.retryableHttpResponseCode`
  *     parses;
  *   - bodies are handed over as they are on the wire: no `Content-Encoding` decoding;
  *   - request bodies are buffered in memory, and sent along with the request once its response is
  *     asked for.
  */
abstract class HttpConnection private[net] (url: URL) extends HttpsURLConnection {

  protected var method                      = "GET"
  protected val requestProperties           = new mutable.LinkedHashMap[String, (String, String)]
  protected var connectTimeout              = 0
  protected var readTimeout                 = 0
  private var doOutput                      = false
  private var output: ByteArrayOutputStream = null
  private var connected                     = false
  private var connectFailure: Throwable     = null
  private var response: HttpConnection.Response = null

  /** Sends the request, and waits for the status line and headers of the final response. */
  protected def openResponse(): HttpConnection.Response

  def getURL: URL = url

  def setRequestProperty(key: String, value: String): Unit = {
    if (connected)
      throw new IllegalStateException("Already connected")
    if (key == null)
      throw new NullPointerException("key is null")
    requestProperties += key.toLowerCase(Locale.ROOT) -> (key, value)
  }

  def getRequestProperty(key: String): String =
    if (key == null) null
    else requestProperties.get(key.toLowerCase(Locale.ROOT)).map(_._2).orNull

  def setConnectTimeout(timeout: Int): Unit = connectTimeout = timeout
  def setReadTimeout(timeout: Int): Unit    = readTimeout = timeout

  def setRequestMethod(method0: String): Unit = {
    if (connected)
      throw new IllegalStateException("Already connected")
    method = method0
  }

  // coursier handles redirections itself, this is only ever called with false
  def setInstanceFollowRedirects(followRedirects: Boolean): Unit =
    if (followRedirects)
      throw new UnsupportedOperationException(
        "Following redirections is not supported on Scala Native"
      )

  def setDoOutput(doOutput0: Boolean): Unit = {
    if (connected)
      throw new IllegalStateException("Already connected")
    doOutput = doOutput0
  }

  def getOutputStream: OutputStream = {
    if (!doOutput)
      throw new ProtocolException(
        "cannot write to a URLConnection if doOutput=false - call setDoOutput(true)"
      )
    if (connected)
      throw new ProtocolException("Cannot write output after reading input.")
    // same as HttpURLConnection
    if (method == "GET")
      method = "POST"
    if (output == null)
      output = new ByteArrayOutputStream
    output
  }

  /** The body to send along with the request, if any (it can be empty) */
  protected def requestBody: Option[Array[Byte]] =
    Option(output).map(_.toByteArray)

  def connect(): Unit =
    if (connectFailure != null)
      throw connectFailure
    else if (!connected)
      try {
        if (url.parsedUri.getHost == null)
          throw new IOException(s"No host in URL $url")
        response = openResponse()
        connected = true
      }
      catch {
        case e: Throwable =>
          connectFailure = e
          throw e
      }

  def getResponseCode: Int = {
    connect()
    response.code
  }

  def getHeaderField(name: String): String = {
    connect()
    if (name == null) s"HTTP/1.1 ${response.code} ${response.message}"
    else response.headers.getOrElse(name.toLowerCase(Locale.ROOT), null)
  }

  def getContentLengthLong: Long =
    Option(getHeaderField("Content-Length")).flatMap(s => scala.util.Try(s.trim.toLong).toOption)
      .getOrElse(-1L)

  def getLastModified: Long =
    Option(getHeaderField("Last-Modified")).flatMap(HttpConnection.parseHttpDate).getOrElse(0L)

  def getContentEncoding: String = getHeaderField("Content-Encoding")

  def getInputStream: InputStream = {
    connect()
    if (response.code >= 400)
      throw new IOException(
        s"Server returned HTTP response code: ${response.code} for URL: $url"
      )
    response.body
  }

  def getErrorStream: InputStream =
    if (!connected) null
    else if (response.code >= 400) response.body
    else null

  def disconnect(): Unit =
    if (response != null)
      try response.body.close()
      catch { case _: IOException => }

  protected def isHttps: Boolean = url.getProtocol == "https"

  /** The port to connect to, defaulted from the protocol */
  protected def port: Int = {
    val p = url.parsedUri.getPort
    if (p > 0) p else if (isHttps) 443 else 80
  }
}

private[coursier] object HttpConnection {

  /** The final response to a request: status, headers (with lower-cased names), and body
    *
    * The body stream reads the response as it arrives. Closing it before its end drops the
    * connection. Reading it to its end lets the connection be re-used.
    */
  final case class Response(
    code: Int,
    message: String,
    headers: Map[String, String],
    body: InputStream
  )

  def apply(url: URL, proxyOpt: Option[Proxy], caFileOpt: Option[String] = None): HttpConnection =
    if (LinktimeInfo.isWindows)
      new WinHttpConnection(url, proxyOpt, caFileOpt)
    else
      new CurlConnection(url, proxyOpt, caFileOpt)

  /** The error for a proxy that didn't let us connect to `host`
    *
    * Has the same "407 Proxy Authentication Required" as the errors of the JVM.
    */
  private[net] def proxyRefused(proxy: Proxy, host: String, port: Int, code: Int): IOException = {
    val status = if (code == 407) s"$code Proxy Authentication Required" else code.toString
    new IOException(
      s"Proxy ${proxy.host}:${proxy.port} refused CONNECT to $host:$port: HTTP $status"
    )
  }

  /** Parses a status line, like `HTTP/1.1 200 OK`, into the status code and message
    *
    * Returns `None` if `line` isn't a status line.
    */
  def parseStatusLine(line: String): Option[(Int, String)] = {
    val parts = line.split(" ", 3)
    if (parts.length < 2 || !parts(0).startsWith("HTTP/")) None
    else
      scala.util.Try(parts(1).toInt).toOption.map { code =>
        (code, if (parts.length > 2) parts(2) else "")
      }
  }

  /** Adds a `Name: value` header line to `headers`
    *
    * Header names are lower-cased - HTTP header names are case-insensitive, and the JVM's
    * `getHeaderField` is too. Repeated headers are joined with ", ", as the JVM does.
    */
  def addHeaderLine(headers: Map[String, String], line: String): Map[String, String] = {
    val idx = line.indexOf(':')
    if (idx <= 0) headers
    else {
      val name  = line.take(idx).trim.toLowerCase(Locale.ROOT)
      val value = line.drop(idx + 1).trim
      headers + (name -> headers.get(name).fold(value)(prev => s"$prev, $value"))
    }
  }

  /** Parses an HTTP header date, e.g. `Last-Modified` or `Retry-After`.
    *
    * Only the RFC 1123 form is understood - the one every server in use sends. The two obsolete
    * forms `HttpURLConnection` also accepts (RFC 850 and asctime) would need `DateTimeFormatter`
    * patterns with `EEE`/`MMM`, which resolve to empty strings unless a scala-java-locales locale
    * database is on the classpath. `RFC_1123_DATE_TIME` carries its own day and month names, so it
    * needs none of that.
    */
  def parseHttpDate(value: String): Option[Long] = {
    import java.time.Instant
    import java.time.format.DateTimeFormatter
    scala.util.Try(
      Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value.trim)).toEpochMilli
    )
      .toOption
  }

  private[net] def checkBounds(b: Array[Byte], off: Int, len: Int): Unit = {
    if (b == null)
      throw new NullPointerException()
    if (off < 0 || len < 0 || len > b.length - off)
      throw new IndexOutOfBoundsException(s"off=$off, len=$len, length=${b.length}")
  }

  /** Request headers to send, minus those the HTTP stack manages itself */
  private[net] def requestHeaders(
    requestProperties: Iterable[(String, (String, String))]
  ): Seq[(String, String)] =
    requestProperties.iterator
      .filter { case (lower, _) => lower != "proxy-authorization" }
      .map(_._2)
      .toVector
}
