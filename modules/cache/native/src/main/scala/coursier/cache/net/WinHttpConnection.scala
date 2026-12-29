package coursier.cache.net

import java.io.{IOException, InputStream}
import java.net.{ConnectException, SocketException, SocketTimeoutException, UnknownHostException}
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.{ScheduledExecutorService, ScheduledFuture, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.scalanative.libc.string
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._
import scala.scalanative.windows.ErrorHandlingApi

import coursier.cache.internal.ThreadUtil

/** Minimal WinHTTP bindings - enough for [[WinHttpConnection]], in synchronous mode.
  *
  * WinHTTP ships with every Windows version since XP SP2. The constants come from `winhttp.h`.
  */
@extern
@link("winhttp")
private[net] object winhttp {

  type HINTERNET = Ptr[Byte]
  type DWORD     = CUnsignedInt
  type BOOL      = CInt

  def WinHttpOpen(
    agent: Ptr[CChar16],
    accessType: DWORD,
    proxy: Ptr[CChar16],
    proxyBypass: Ptr[CChar16],
    flags: DWORD
  ): HINTERNET = extern
  def WinHttpConnect(
    session: HINTERNET,
    serverName: Ptr[CChar16],
    port: CUnsignedShort,
    reserved: DWORD
  ): HINTERNET = extern
  def WinHttpOpenRequest(
    connect: HINTERNET,
    verb: Ptr[CChar16],
    objectName: Ptr[CChar16],
    version: Ptr[CChar16],
    referrer: Ptr[CChar16],
    acceptTypes: Ptr[Ptr[CChar16]],
    flags: DWORD
  ): HINTERNET = extern
  def WinHttpAddRequestHeaders(
    request: HINTERNET,
    headers: Ptr[CChar16],
    headersLength: DWORD,
    modifiers: DWORD
  ): BOOL = extern
  def WinHttpSetTimeouts(
    handle: HINTERNET,
    resolveTimeout: CInt,
    connectTimeout: CInt,
    sendTimeout: CInt,
    receiveTimeout: CInt
  ): BOOL = extern
  def WinHttpSetOption(
    handle: HINTERNET,
    option: DWORD,
    buffer: Ptr[Byte],
    bufferLength: DWORD
  ): BOOL = extern
  def WinHttpQueryOption(
    handle: HINTERNET,
    option: DWORD,
    buffer: Ptr[Byte],
    bufferLength: Ptr[DWORD]
  ): BOOL = extern
  def WinHttpSetCredentials(
    request: HINTERNET,
    authTargets: DWORD,
    authScheme: DWORD,
    userName: Ptr[CChar16],
    password: Ptr[CChar16],
    params: Ptr[Byte]
  ): BOOL = extern
  @blocking
  def WinHttpSendRequest(
    request: HINTERNET,
    headers: Ptr[CChar16],
    headersLength: DWORD,
    optional: Ptr[Byte],
    optionalLength: DWORD,
    totalLength: DWORD,
    context: Ptr[Byte]
  ): BOOL = extern
  @blocking
  def WinHttpReceiveResponse(request: HINTERNET, reserved: Ptr[Byte]): BOOL = extern
  def WinHttpQueryHeaders(
    request: HINTERNET,
    infoLevel: DWORD,
    name: Ptr[CChar16],
    buffer: Ptr[Byte],
    bufferLength: Ptr[DWORD],
    index: Ptr[DWORD]
  ): BOOL = extern
  @blocking
  def WinHttpQueryDataAvailable(
    request: HINTERNET,
    numberOfBytesAvailable: Ptr[DWORD]
  ): BOOL = extern
  @blocking
  def WinHttpReadData(
    request: HINTERNET,
    buffer: Ptr[Byte],
    numberOfBytesToRead: DWORD,
    numberOfBytesRead: Ptr[DWORD]
  ): BOOL = extern
  def WinHttpCloseHandle(handle: HINTERNET): BOOL = extern
}

private[net] object WinHttpConstants {
  final val WINHTTP_ACCESS_TYPE_NO_PROXY    = 1
  final val WINHTTP_ACCESS_TYPE_NAMED_PROXY = 3

  final val WINHTTP_FLAG_ESCAPE_DISABLE       = 0x00000040
  final val WINHTTP_FLAG_ESCAPE_DISABLE_QUERY = 0x00000080
  final val WINHTTP_FLAG_SECURE               = 0x00800000

  final val WINHTTP_ADDREQ_FLAG_ADD     = 0x20000000
  final val WINHTTP_ADDREQ_FLAG_REPLACE = 0x80000000

  final val WINHTTP_QUERY_RAW_HEADERS_CRLF = 22

  final val WINHTTP_OPTION_DISABLE_FEATURE          = 63
  final val WINHTTP_OPTION_RESOLVE_TIMEOUT          = 2
  final val WINHTTP_OPTION_CONNECT_TIMEOUT          = 3
  final val WINHTTP_OPTION_SEND_TIMEOUT             = 5
  final val WINHTTP_OPTION_RECEIVE_TIMEOUT          = 6
  final val WINHTTP_OPTION_RECEIVE_RESPONSE_TIMEOUT = 7
  final val WINHTTP_DISABLE_COOKIES                 = 0x00000001
  final val WINHTTP_DISABLE_REDIRECTS               = 0x00000002

  final val WINHTTP_AUTH_TARGET_PROXY = 0x00000001
  final val WINHTTP_AUTH_SCHEME_BASIC = 0x00000001

  final val ERROR_INSUFFICIENT_BUFFER              = 122
  final val ERROR_WINHTTP_TIMEOUT                  = 12002
  final val WSAETIMEDOUT                           = 10060
  final val ERROR_WINHTTP_NAME_NOT_RESOLVED        = 12007
  final val ERROR_WINHTTP_CANNOT_CONNECT           = 12029
  final val ERROR_WINHTTP_CONNECTION_ERROR         = 12030
  final val ERROR_WINHTTP_SECURE_CERT_DATE_INVALID = 12037
  final val ERROR_WINHTTP_SECURE_CERT_CN_INVALID   = 12038
  final val ERROR_WINHTTP_CLIENT_AUTH_CERT_NEEDED  = 12044
  final val ERROR_WINHTTP_SECURE_INVALID_CA        = 12045
  final val ERROR_WINHTTP_SECURE_CERT_REV_FAILED   = 12057
  final val ERROR_WINHTTP_INVALID_SERVER_RESPONSE  = 12152
  final val ERROR_WINHTTP_SECURE_CHANNEL_ERROR     = 12157
  final val ERROR_WINHTTP_SECURE_INVALID_CERT      = 12169
  final val ERROR_WINHTTP_SECURE_CERT_REVOKED      = 12170
  final val ERROR_WINHTTP_SECURE_FAILURE           = 12175
  final val ERROR_WINHTTP_SECURE_CERT_WRONG_USAGE  = 12179

  val tlsErrors: Set[Int] = Set(
    ERROR_WINHTTP_SECURE_CERT_DATE_INVALID,
    ERROR_WINHTTP_SECURE_CERT_CN_INVALID,
    ERROR_WINHTTP_CLIENT_AUTH_CERT_NEEDED,
    ERROR_WINHTTP_SECURE_INVALID_CA,
    ERROR_WINHTTP_SECURE_CERT_REV_FAILED,
    ERROR_WINHTTP_SECURE_CHANNEL_ERROR,
    ERROR_WINHTTP_SECURE_INVALID_CERT,
    ERROR_WINHTTP_SECURE_CERT_REVOKED,
    ERROR_WINHTTP_SECURE_FAILURE,
    ERROR_WINHTTP_SECURE_CERT_WRONG_USAGE
  )
}

/** `http` / `https` connections on Windows, backed by WinHTTP.
  *
  * WinHTTP pools connections per session handle, so sessions are kept for the lifetime of the
  * process, one per proxy. TLS goes through SChannel, against the Windows certificate store.
  */
private[net] final class WinHttpConnection(
  url: URL,
  proxyOpt: Option[Proxy],
  caFileOpt: Option[String]
) extends HttpConnection(url) {

  import WinHttpConstants._

  protected def openResponse(): HttpConnection.Response = {
    if (caFileOpt.nonEmpty)
      throw new IOException("Custom CA files are not supported on Windows")

    val session = WinHttpConnection.session(proxyOpt)
    val uri     = url.parsedUri
    val host    = uri.getHost.stripPrefix("[").stripSuffix("]")
    val target = {
      val p = Option(uri.getRawPath).filter(_.nonEmpty).getOrElse("/")
      Option(uri.getRawQuery).fold(p)(q => s"$p?$q")
    }

    var connectHandle: winhttp.HINTERNET = null
    var request: winhttp.HINTERNET       = null
    try {
      Zone.acquire { implicit z =>
        connectHandle =
          winhttp.WinHttpConnect(session, wide(host), port.toUShort, 0.toUInt)
        if (connectHandle == null)
          throw WinHttpConnection.error(s"Cannot connect to $url", connectPhase = true)

        val flags =
          WINHTTP_FLAG_ESCAPE_DISABLE | WINHTTP_FLAG_ESCAPE_DISABLE_QUERY |
            (if (isHttps) WINHTTP_FLAG_SECURE else 0)
        request = winhttp.WinHttpOpenRequest(
          connectHandle,
          wide(method),
          wide(target),
          null, // HTTP/1.1
          null,
          null,
          flags.toUInt
        )
        if (request == null)
          throw WinHttpConnection.error(s"Cannot open request to $url", connectPhase = true)

        val disabled = stackalloc[CUnsignedInt]()
        !disabled = (WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_COOKIES).toUInt
        if (
          winhttp.WinHttpSetOption(
            request,
            WINHTTP_OPTION_DISABLE_FEATURE.toUInt,
            disabled.asInstanceOf[Ptr[Byte]],
            sizeof[CUnsignedInt].toUInt
          ) == 0
        )
          throw WinHttpConnection.error(
            s"Cannot disable redirects and cookies for $url",
            connectPhase = true
          )

        // Without a connect timeout, WinHTTP's default (60 seconds) applies. Without a read timeout,
        // we wait as long as it takes, like the JVM does: cache servers, that we don't set a read
        // timeout for, only respond once they're done downloading things.
        val c = if (connectTimeout > 0) connectTimeout else 60000
        val r = if (readTimeout > 0) readTimeout else -1
        if (winhttp.WinHttpSetTimeouts(request, c, c, r, r) == 0)
          throw WinHttpConnection.error(s"Cannot set timeouts of $url", connectPhase = true)
        // the receive timeout above only applies to body reads, waiting for the response
        // headers has its own timeout (90 seconds by default), for which -1 isn't documented as
        // meaning infinite
        val receiveResponseTimeout = stackalloc[CUnsignedInt]()
        !receiveResponseTimeout = (if (readTimeout > 0) readTimeout else Int.MaxValue).toUInt
        if (
          winhttp.WinHttpSetOption(
            request,
            WINHTTP_OPTION_RECEIVE_RESPONSE_TIMEOUT.toUInt,
            receiveResponseTimeout.asInstanceOf[Ptr[Byte]],
            sizeof[CUnsignedInt].toUInt
          ) == 0
        )
          throw WinHttpConnection.error(
            s"Cannot set the response timeout of $url",
            connectPhase = true
          )
        if (WinHttpConnection.debug)
          WinHttpConnection.log(
            s"$method $url: connectTimeout=$connectTimeout readTimeout=$readTimeout, " +
              WinHttpConnection.timeouts(request)
          )

        val headers = HttpConnection.requestHeaders(requestProperties)
        if (headers.nonEmpty) {
          val str = headers.map { case (k, v) => s"$k: $v" }.mkString("\r\n")
          if (
            winhttp.WinHttpAddRequestHeaders(
              request,
              wide(str),
              (-1).toUInt,
              (WINHTTP_ADDREQ_FLAG_ADD | WINHTTP_ADDREQ_FLAG_REPLACE).toUInt
            ) == 0
          )
            throw WinHttpConnection.error(
              s"Cannot set request headers of $url",
              connectPhase = true
            )
        }
      }

      // send closes the request handle when it times out, it mustn't be closed a second time
      def sendRequest(): (Int, String, Map[String, String]) =
        try send(request)
        catch {
          case e: WinHttpConnection.RequestTimedOut =>
            request = null
            throw e
        }

      var response      = sendRequest()
      val proxyCredsOpt = proxyCredentials
      if (response._1 == 407 && proxyCredsOpt.nonEmpty) {
        val (user, password) = proxyCredsOpt.get
        val ok = Zone.acquire { implicit z =>
          winhttp.WinHttpSetCredentials(
            request,
            WINHTTP_AUTH_TARGET_PROXY.toUInt,
            WINHTTP_AUTH_SCHEME_BASIC.toUInt,
            wide(user),
            wide(password),
            null
          )
        }
        if (ok != 0)
          response = sendRequest()
      }

      val (code, message, headers) = response
      if (code == 407 && proxyOpt.nonEmpty && isHttps)
        throw HttpConnection.proxyRefused(proxyOpt.get, uri.getHost, port, code)

      val body = new WinHttpBodyStream(request, connectHandle, url)
      request = null
      connectHandle = null
      HttpConnection.Response(code, message, headers, body)
    }
    finally {
      if (request != null) winhttp.WinHttpCloseHandle(request)
      if (connectHandle != null) winhttp.WinHttpCloseHandle(connectHandle)
    }
  }

  /** User name and password of a `Proxy-Authorization: Basic …` header, if any */
  private def proxyCredentials: Option[(String, String)] =
    requestProperties.get("proxy-authorization").map(_._2.trim).flatMap { value =>
      val prefix = "Basic "
      if (value.regionMatches(true, 0, prefix, 0, prefix.length)) {
        val decoded = scala.util.Try(
          new String(
            Base64.getDecoder.decode(value.drop(prefix.length).trim),
            StandardCharsets.UTF_8
          )
        ).toOption
        decoded.map { s =>
          val idx = s.indexOf(':')
          if (idx < 0) (s, "") else (s.take(idx), s.drop(idx + 1))
        }
      }
      else None
    }

  /** Sends the request and waits for the response headers
    *
    * On a real Windows (not under Wine), `WinHttpSendRequest` blocks until the response comes, and
    * none of the WinHTTP timeouts covers that wait. With a read timeout, a watchdog closes the
    * request handle once the connect and read timeouts have both elapsed - that's how a blocking
    * call is cancelled in synchronous mode - and this throws a [[SocketTimeoutException]], having
    * closed `request`. Connecting is part of that wait, so the read timeout effectively runs from
    * the start of the request rather than from the connection, with the connect timeout added to
    * it.
    */
  private def send(
    request: winhttp.HINTERNET
  ): (Int, String, Map[String, String]) = Zone.acquire { implicit z =>
    val start     = System.nanoTime()
    def elapsed() = s"${(System.nanoTime() - start) / 1000000L} ms"

    val watchdogOpt =
      if (readTimeout > 0) {
        val budget = (if (connectTimeout > 0) connectTimeout else 60000).toLong + readTimeout
        Some(WinHttpConnection.Watchdog.start(request, budget, s"$method $url"))
      }
      else None
    // Stops the watchdog, and throws if it fired, whatever happened in the meantime (it closed
    // the handle then, which the caller mustn't close again)
    def stopWatchdog(): Unit =
      if (!watchdogOpt.forall(_.finish()))
        throw new WinHttpConnection.RequestTimedOut(s"Read timed out after ${elapsed()} ($url)")

    // WinHTTP reads the body from that buffer until the response is received
    val body = requestBody.getOrElse(Array.emptyByteArray)
    val bodyPtr =
      if (body.isEmpty) null
      else {
        val ptr = alloc[Byte](body.length)
        string.memcpy(ptr, body.at(0), body.length.toCSize)
        ptr
      }

    if (
      winhttp.WinHttpSendRequest(
        request,
        null,
        0.toUInt,
        bodyPtr,
        body.length.toUInt,
        body.length.toUInt,
        null
      ) == 0
    ) {
      val e = WinHttpConnection.error(s"Cannot send request to $url", connectPhase = true)
      stopWatchdog()
      throw e
    }
    if (WinHttpConnection.debug)
      WinHttpConnection.log(s"$method $url: request sent after ${elapsed()}")
    if (winhttp.WinHttpReceiveResponse(request, null) == 0) {
      val e = WinHttpConnection.error(
        s"Error receiving response from $url after ${elapsed()}",
        connectPhase = false
      )
      stopWatchdog()
      throw e
    }
    stopWatchdog()
    if (WinHttpConnection.debug)
      WinHttpConnection.log(s"$method $url: response headers received after ${elapsed()}")

    val raw   = WinHttpConnection.rawHeaders(request, url)
    val lines = raw.split("\r\n").iterator.filter(_.nonEmpty).toVector
    val (code, message) = lines.headOption.flatMap(HttpConnection.parseStatusLine).getOrElse {
      throw new IOException(s"Malformed response from $url: ${lines.headOption.getOrElse("")}")
    }
    val headers = lines.drop(1).foldLeft(Map.empty[String, String])(HttpConnection.addHeaderLine)
    (code, message, headers)
  }

  private def wide(s: String)(implicit z: Zone): Ptr[CChar16] =
    toCWideStringUTF16LE(s)
}

private[net] object WinHttpConnection {

  import WinHttpConstants._

  /** Logs to stderr the timeouts WinHTTP reports, how long requests take, and errors.
    *
    * Off by default, the `coursier.winhttp.debug` Java property or the `COURSIER_WINHTTP_DEBUG`
    * environment variable set to `true` enable it (WinHTTP behaves differently under Wine and on a
    * real Windows, in timeouts in particular).
    */
  private[net] val debug: Boolean =
    java.lang.Boolean.getBoolean("coursier.winhttp.debug") ||
    java.lang.Boolean.parseBoolean(System.getenv("COURSIER_WINHTTP_DEBUG"))

  private[net] def log(message: String): Unit =
    System.err.println(s"[winhttp] $message")

  /** The timeouts WinHTTP holds for a handle, read back with `WinHttpQueryOption` */
  private[net] def timeouts(handle: winhttp.HINTERNET): String = {
    val options = Seq(
      "resolve"         -> WINHTTP_OPTION_RESOLVE_TIMEOUT,
      "connect"         -> WINHTTP_OPTION_CONNECT_TIMEOUT,
      "send"            -> WINHTTP_OPTION_SEND_TIMEOUT,
      "receive"         -> WINHTTP_OPTION_RECEIVE_TIMEOUT,
      "receiveResponse" -> WINHTTP_OPTION_RECEIVE_RESPONSE_TIMEOUT
    )
    val value = stackalloc[CUnsignedInt]()
    val size  = stackalloc[CUnsignedInt]()
    options
      .map { case (name, option) =>
        !value = 0.toUInt
        !size = sizeof[CUnsignedInt].toUInt
        val res =
          if (
            winhttp.WinHttpQueryOption(
              handle,
              option.toUInt,
              value.asInstanceOf[Ptr[Byte]],
              size
            ) == 0
          )
            s"error ${ErrorHandlingApi.GetLastError()}"
          else
            (!value).toString
        s"$name=$res"
      }
      .mkString("WinHTTP timeouts: ", " ", "")
  }

  /** A [[SocketTimeoutException]] thrown once the watchdog closed the request handle */
  final class RequestTimedOut(message: String) extends SocketTimeoutException(message)

  private lazy val watchdogScheduler: ScheduledExecutorService =
    ThreadUtil.fixedScheduledThreadPool(1, "coursier-winhttp-timeouts")

  /** Closes a request handle if [[finish]] isn't called within `timeoutMs` milliseconds */
  final class Watchdog private (request: winhttp.HINTERNET, description: String) {
    // 0: running, 1: finished, 2: timed out (and request closed)
    private val state                                = new AtomicInteger(0)
    @volatile private var future: ScheduledFuture[_] = null

    private def fire(): Unit =
      if (state.compareAndSet(0, 2)) {
        if (debug)
          log(s"$description: timed out, closing the request handle")
        winhttp.WinHttpCloseHandle(request)
        ()
      }

    def timedOut: Boolean = state.get() == 2

    /** Stops the watchdog, false if it timed out (and closed the request handle) already */
    def finish(): Boolean =
      if (state.compareAndSet(0, 1)) {
        val f = future
        if (f != null) f.cancel(false)
        true
      }
      else state.get() == 1
  }

  object Watchdog {
    def start(request: winhttp.HINTERNET, timeoutMs: Long, description: String): Watchdog = {
      val w = new Watchdog(request, description)
      w.future = watchdogScheduler.schedule(
        new Runnable {
          def run(): Unit = w.fire()
        },
        timeoutMs,
        TimeUnit.MILLISECONDS
      )
      w
    }
  }

  private val lock     = new Object
  private var sessions = Map.empty[Option[Proxy], winhttp.HINTERNET]

  def session(proxyOpt: Option[Proxy]): winhttp.HINTERNET = lock.synchronized {
    sessions.getOrElse(
      proxyOpt, {
        val s = Zone.acquire { implicit z =>
          proxyOpt match {
            case None =>
              winhttp.WinHttpOpen(
                toCWideStringUTF16LE("Coursier"),
                WINHTTP_ACCESS_TYPE_NO_PROXY.toUInt,
                null,
                null,
                0.toUInt
              )
            case Some(proxy) =>
              val host =
                if (proxy.host.contains(":") && !proxy.host.startsWith("[")) s"[${proxy.host}]"
                else proxy.host
              winhttp.WinHttpOpen(
                toCWideStringUTF16LE("Coursier"),
                WINHTTP_ACCESS_TYPE_NAMED_PROXY.toUInt,
                toCWideStringUTF16LE(s"$host:${proxy.port}"),
                null,
                0.toUInt
              )
          }
        }
        if (s == null)
          throw error("Cannot initialize WinHTTP", connectPhase = true)
        sessions += proxyOpt -> s
        s
      }
    )
  }

  def rawHeaders(request: winhttp.HINTERNET, url: URL): String = {
    val size = stackalloc[CUnsignedInt]()
    !size = 0.toUInt
    winhttp.WinHttpQueryHeaders(
      request,
      WINHTTP_QUERY_RAW_HEADERS_CRLF.toUInt,
      null,
      null,
      size,
      null
    )
    val lastError = ErrorHandlingApi.GetLastError().toInt
    if (lastError != ERROR_INSUFFICIENT_BUFFER)
      throw error(s"Cannot read response headers from $url", connectPhase = false)
    // size is in bytes, and includes the terminating NUL
    val buf = new Array[Byte]((!size).toInt + 2)
    if (
      winhttp.WinHttpQueryHeaders(
        request,
        WINHTTP_QUERY_RAW_HEADERS_CRLF.toUInt,
        null,
        buf.at(0),
        size,
        null
      ) == 0
    )
      throw error(s"Cannot read response headers from $url", connectPhase = false)
    new String(buf, 0, (!size).toInt, StandardCharsets.UTF_16LE)
  }

  def error(context: => String, connectPhase: Boolean, bodyPhase: Boolean = false): IOException = {
    // first thing, before anything else gets a chance to overwrite it
    val code = ErrorHandlingApi.GetLastError().toInt
    val msg  = s"$context (WinHTTP error $code)"
    if (debug)
      log(msg)
    code match {
      // The server hung up in the middle of the body. Like curl's CURLE_PARTIAL_FILE and the
      // JVM's "Premature EOF", this is a plain IOException rather than a SocketException, so that
      // Downloader doesn't retry the download straight away (what was received is in the .part
      // file, for the next attempt to resume from).
      // A real Windows reports a chunked body cut at a chunk boundary as an invalid response,
      // Wine as a connection error
      case ERROR_WINHTTP_CONNECTION_ERROR | ERROR_WINHTTP_INVALID_SERVER_RESPONSE if bodyPhase =>
        new IOException(s"Premature EOF: $msg")
      // Wine reports the Winsock WSAETIMEDOUT rather than the WinHTTP timeout code
      case ERROR_WINHTTP_TIMEOUT | WSAETIMEDOUT =>
        // Matches the JDK messages, "connect timed out" being checked by
        // Downloader.isConnectFailure
        new SocketTimeoutException(if (connectPhase) "connect timed out" else "Read timed out")
      case ERROR_WINHTTP_NAME_NOT_RESOLVED => new UnknownHostException(msg)
      case ERROR_WINHTTP_CANNOT_CONNECT    => new ConnectException(msg)
      case ERROR_WINHTTP_CONNECTION_ERROR | ERROR_WINHTTP_INVALID_SERVER_RESPONSE =>
        new SocketException(msg)
      case c if tlsErrors.contains(c) =>
        if (bodyPhase) new SSLException(msg) else new SSLHandshakeException(msg)
      case _ => new IOException(msg)
    }
  }
}

private[net] final class WinHttpBodyStream(
  request: winhttp.HINTERNET,
  connectHandle: winhttp.HINTERNET,
  url: URL
) extends InputStream {

  private val closed = new AtomicBoolean(false)
  private var eof    = false
  private val one    = new Array[Byte](1)

  def read(): Int = {
    val n = read(one, 0, 1)
    if (n <= 0) -1 else one(0).toInt & 0xff
  }

  override def read(b: Array[Byte], off: Int, len: Int): Int = {
    HttpConnection.checkBounds(b, off, len)
    if (closed.get())
      throw new IOException("Stream closed")
    if (len == 0) 0
    else if (eof) -1
    else {
      // Only ask WinHttpReadData for what is already there: on Windows, a read that runs past
      // the data received so far and then hits a connection error fails as a whole, and the
      // bytes it had already received are lost (a chunked body truncated at a chunk boundary
      // then left nothing in the .part file to resume from).
      val available = stackalloc[CUnsignedInt]()
      !available = 0.toUInt
      if (winhttp.WinHttpQueryDataAvailable(request, available) == 0)
        throw bodyError()
      val toRead = math.min(len.toLong, (!available).toLong).toInt
      if (toRead == 0) {
        eof = true
        -1
      }
      else {
        val readCount = stackalloc[CUnsignedInt]()
        !readCount = 0.toUInt
        if (winhttp.WinHttpReadData(request, b.at(off), toRead.toUInt, readCount) == 0)
          throw bodyError()
        val n = (!readCount).toInt
        if (n == 0) {
          eof = true
          -1
        }
        else n
      }
    }
  }

  private def bodyError(): IOException =
    WinHttpConnection.error(
      s"Error reading response from $url",
      connectPhase = false,
      bodyPhase = true
    )

  override def close(): Unit =
    if (closed.compareAndSet(false, true)) {
      winhttp.WinHttpCloseHandle(request)
      winhttp.WinHttpCloseHandle(connectHandle)
      ()
    }
}
