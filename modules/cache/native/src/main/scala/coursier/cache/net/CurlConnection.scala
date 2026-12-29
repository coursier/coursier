package coursier.cache.net

import java.io.{IOException, InputStream}
import java.net.{ConnectException, SocketException, SocketTimeoutException, UnknownHostException}
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.util.concurrent.ConcurrentLinkedQueue

import scala.collection.mutable
import scala.scalanative.libc.{stdlib, string}
import scala.scalanative.posix.signal
import scala.scalanative.runtime.Intrinsics.{castLongToRawPtr, castRawPtrToLong}
import scala.scalanative.runtime.{fromRawPtr, toRawPtr}
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._
import scala.util.control.NonFatal

import coursier.cache.net.CurlConstants._

/** `http` / `https` connections on Linux and macOS, backed by libcurl.
  *
  * All the transfers go through a single libcurl multi handle, driven by [[CurlEngine]], so that
  * they share its connection pool: a connection is put back in it once a response has been read to
  * its end, and the next request to the same host re-uses it, saving a TCP and TLS handshake.
  */
private[net] final class CurlConnection(
  url: URL,
  proxyOpt: Option[Proxy],
  caFileOpt: Option[String]
) extends HttpConnection(url) {

  protected def openResponse(): HttpConnection.Response = {
    val req = new CurlRequest(
      url = url,
      method = method,
      headers = HttpConnection.requestHeaders(requestProperties),
      bodyOpt = requestBody,
      proxyOpt = proxyOpt,
      proxyAuthorizationOpt = requestProperties.get("proxy-authorization").map(_._2),
      caFileOpt = caFileOpt,
      connectTimeoutMs = connectTimeout,
      readTimeoutMs = readTimeout
    )
    CurlEngine.submit(CurlEngine.Start(req))
    req.awaitHeaders()
  }
}

/** A transfer, shared between the thread reading its response and the [[CurlEngine]] thread
  *
  * The fields below the `I/O thread only` line are only ever accessed from the engine thread. The
  * others are guarded by the monitor of this object.
  */
private[net] final class CurlRequest(
  val url: URL,
  val method: String,
  val headers: Seq[(String, String)],
  val bodyOpt: Option[Array[Byte]],
  val proxyOpt: Option[Proxy],
  val proxyAuthorizationOpt: Option[String],
  val caFileOpt: Option[String],
  val connectTimeoutMs: Int,
  val readTimeoutMs: Int
) {

  private var statusCode           = -1
  private var statusMessage        = ""
  private var headerMap            = Map.empty[String, String]
  private var headersDone          = false
  private val chunks               = new java.util.ArrayDeque[Array[Byte]]
  private var chunkOffset          = 0
  private var buffered             = 0L
  private var paused               = false
  private var finished             = false
  private var failure: IOException = null
  private var closed               = false

  // I/O thread only
  var id: Long                    = 0L
  var easy: curl.CURL             = null
  var headerList: curl.Slist      = null
  var proxyHeaderList: curl.Slist = null
  var errorBuffer: Ptr[Byte]      = null
  var connectedSeen               = false
  var lastActivityNs              = 0L

  private def isInterim(code: Int): Boolean =
    code >= 100 && code < 200 && code != 101

  /** Called by the engine thread for each header line, status lines included */
  def onHeaderLine(line: String): Unit = synchronized {
    if (!headersDone)
      if (line.startsWith("HTTP/"))
        HttpConnection.parseStatusLine(line) match {
          case Some((code, message)) =>
            statusCode = code
            statusMessage = message
            headerMap = Map.empty
          case None =>
        }
      else if (line.isEmpty) {
        if (statusCode >= 0 && !isInterim(statusCode)) {
          headersDone = true
          notifyAll()
        }
      }
      else
        headerMap = HttpConnection.addHeaderLine(headerMap, line)
  }

  /** Called by the engine thread with a piece of the body
    *
    * Returns false if the transfer should be paused, the piece being left with libcurl, that hands
    * it over again once the transfer is resumed.
    */
  def onBody(ptr: Ptr[Byte], len: Int): Boolean = synchronized {
    if (closed) true // dropped
    else if (buffered >= CurlRequest.maxBuffered) {
      paused = true
      false
    }
    else {
      if (!headersDone) {
        headersDone = true
        notifyAll()
      }
      if (len > 0) {
        val arr = new Array[Byte](len)
        string.memcpy(arr.at(0), ptr, len.toCSize)
        chunks.addLast(arr)
        buffered += len
        notifyAll()
      }
      true
    }
  }

  /** Called by the engine thread once the transfer is over */
  def onDone(codeOpt: Option[Int], error: IOException): Unit = synchronized {
    if (!headersDone && error == null)
      for (code <- codeOpt) {
        statusCode = code
        headersDone = true
      }
    if (error != null) failure = error
    else finished = true
    notifyAll()
  }

  def isPaused: Boolean = synchronized(paused)

  def isChunked: Boolean = synchronized {
    headerMap.get(
      "transfer-encoding"
    ).exists(_.toLowerCase(java.util.Locale.ROOT).contains("chunked"))
  }

  def awaitHeaders(): HttpConnection.Response = synchronized {
    while (!headersDone && failure == null && !finished)
      wait()
    if (headersDone)
      HttpConnection.Response(statusCode, statusMessage, headerMap, new CurlBodyStream(this))
    else if (failure != null)
      throw failure
    else
      throw new IOException(s"No response received from ${url.rawUrl}")
  }

  /** Reads some of the body, blocking until some is available, or the transfer is over */
  def read(b: Array[Byte], off: Int, len: Int): Int = {
    var resume = false
    val n = synchronized {
      while (buffered == 0L && !finished && failure == null && !closed)
        wait()
      if (closed)
        throw new IOException("Stream closed")
      if (buffered > 0L) {
        var copied = 0
        while (copied < len && !chunks.isEmpty) {
          val chunk = chunks.peekFirst()
          val n0    = math.min(len - copied, chunk.length - chunkOffset)
          System.arraycopy(chunk, chunkOffset, b, off + copied, n0)
          copied += n0
          chunkOffset += n0
          if (chunkOffset == chunk.length) {
            chunks.removeFirst()
            chunkOffset = 0
          }
        }
        buffered -= copied
        if (paused && buffered <= CurlRequest.maxBuffered / 2) {
          paused = false
          resume = true
        }
        copied
      }
      else if (failure != null)
        throw failure
      else
        -1
    }
    if (resume)
      CurlEngine.submit(CurlEngine.Resume(this))
    n
  }

  def available(): Int = synchronized {
    math.min(buffered, Int.MaxValue.toLong).toInt
  }

  def close(): Unit = {
    val cancel = synchronized {
      if (closed) false
      else {
        closed = true
        chunks.clear()
        buffered = 0L
        notifyAll()
        !finished && failure == null
      }
    }
    if (cancel)
      CurlEngine.submit(CurlEngine.Cancel(this))
  }
}

private[net] object CurlRequest {

  /** How much of a response is buffered before its transfer is paused, waiting for its reader */
  final val maxBuffered = 512L * 1024L
}

private[net] final class CurlBodyStream(req: CurlRequest) extends InputStream {
  private val one = new Array[Byte](1)
  def read(): Int = {
    val n = read(one, 0, 1)
    if (n <= 0) -1 else one(0).toInt & 0xff
  }
  override def read(b: Array[Byte], off: Int, len: Int): Int = {
    HttpConnection.checkBounds(b, off, len)
    if (len == 0) 0
    else req.read(b, off, len)
  }
  override def available(): Int = req.available()
  override def close(): Unit    = req.close()
}

/** Drives the transfers of all [[CurlConnection]]s, from a single thread.
  *
  * libcurl's multi interface is not thread-safe, but it's the one that shares a connection pool
  * between transfers (sharing one between threads with a share handle is explicitly unsupported).
  * So one thread owns the multi handle, and the threads of the connections talk to it via a queue
  * of commands, waking it up with `curl_multi_wakeup`, the one function that can be called from
  * other threads.
  *
  * libcurl pushes the response bodies via callbacks, while `URLConnection` users pull them from an
  * `InputStream`. Bodies are buffered in [[CurlRequest]] until they're read, and a transfer whose
  * reader lags behind is paused, so that what's buffered stays bounded.
  *
  * Read timeouts are enforced here, as libcurl has no direct counterpart of them: a transfer that
  * got no data for longer than its read timeout, once connected, fails with a
  * `SocketTimeoutException`, as it would on the JVM.
  */
private[net] object CurlEngine {

  sealed abstract class Command             extends Product with Serializable
  final case class Start(req: CurlRequest)  extends Command
  final case class Resume(req: CurlRequest) extends Command
  final case class Cancel(req: CurlRequest) extends Command

  private val commands = new ConcurrentLinkedQueue[Command]

  private lazy val multi: curl.CURLM = {
    // Writing to a socket whose peer already closed raises SIGPIPE, whose default action
    // terminates the process. libcurl avoids it as much as it can, but with CURLOPT_NOSIGNAL
    // (required in multi-threaded programs) it doesn't guarantee it.
    signal.signal(signal.SIGPIPE, signal.SIG_IGN)
    val initRes = curl.curl_global_init(CURL_GLOBAL_ALL.toSize)
    if (initRes != CURLE_OK)
      throw new IOException(s"Cannot initialize libcurl (${curlError(initRes)})")
    val m = curl.curl_multi_init()
    if (m == null)
      throw new IOException("Cannot initialize libcurl (curl_multi_init failed)")
    val t = new Thread(() => loop(m), "coursier-curl")
    t.setDaemon(true)
    t.start()
    m
  }

  def submit(command: Command): Unit = {
    val m = multi
    commands.add(command)
    curl.curl_multi_wakeup(m)
  }

  private def curlError(code: Int): String =
    fromCString(curl.curl_easy_strerror(code))

  // I/O thread state
  private val active = new mutable.LongMap[CurlRequest]
  private var nextId = 1L

  private def idToPtr(id: Long): Ptr[Byte]  = fromRawPtr[Byte](castLongToRawPtr(id))
  private def ptrToId(ptr: Ptr[Byte]): Long = castRawPtrToLong(toRawPtr(ptr))

  private val writeCallback =
    CFuncPtr4.fromScalaFunction[Ptr[Byte], CSize, CSize, Ptr[Byte], CSize] {
      (ptr, size, nmemb, userData) =>
        val len = (size * nmemb).toInt
        active.get(ptrToId(userData)) match {
          case Some(req) =>
            if (req.onBody(ptr, len)) {
              req.lastActivityNs = System.nanoTime()
              len.toCSize
            }
            else
              CURL_WRITEFUNC_PAUSE.toCSize
          case None =>
            0.toCSize // aborts the transfer
        }
    }

  private val headerCallback =
    CFuncPtr4.fromScalaFunction[Ptr[Byte], CSize, CSize, Ptr[Byte], CSize] {
      (ptr, size, nmemb, userData) =>
        val len = (size * nmemb).toInt
        active.get(ptrToId(userData)) match {
          case Some(req) =>
            val arr = new Array[Byte](len)
            if (len > 0)
              string.memcpy(arr.at(0), ptr, len.toCSize)
            var end = len
            while (end > 0 && (arr(end - 1) == '\n' || arr(end - 1) == '\r'))
              end -= 1
            req.lastActivityNs = System.nanoTime()
            req.onHeaderLine(new String(arr, 0, end, ISO_8859_1))
            len.toCSize
          case None =>
            0.toCSize
        }
    }

  private def loop(m: curl.CURLM): Unit = {
    val running = stdlib.malloc(sizeof[CInt]).asInstanceOf[Ptr[CInt]]
    val queued  = stdlib.malloc(sizeof[CInt]).asInstanceOf[Ptr[CInt]]
    while (true)
      try {
        var cmd = commands.poll()
        while (cmd != null) {
          handle(m, cmd)
          cmd = commands.poll()
        }
        curl.curl_multi_perform(m, running)
        var msg = curl.curl_multi_info_read(m, queued)
        while (msg != null) {
          if (!msg.asInstanceOf[Ptr[CInt]] == CURLMSG_DONE) {
            val easy   = !(msg + 8).asInstanceOf[Ptr[Ptr[Byte]]]
            val result = !(msg + 16).asInstanceOf[Ptr[CInt]]
            done(m, easy, result)
          }
          msg = curl.curl_multi_info_read(m, queued)
        }
        checkReadTimeouts(m)
        curl.curl_multi_poll(m, null, 0.toUInt, pollTimeoutMs(), null)
      }
      catch {
        case NonFatal(e) =>
          // Don't leave anyone waiting for transfers this thread may not be driving anymore
          for (req <- active.values.toVector)
            finish(m, req, None, new IOException("Unexpected libcurl error", e))
      }
  }

  private def pollTimeoutMs(): Int =
    active.valuesIterator
      .filter(r => r.readTimeoutMs > 0 && r.connectedSeen)
      .map(r => math.max(10, math.min(r.readTimeoutMs / 2, 1000)))
      .foldLeft(1000)(math.min)

  private def handle(m: curl.CURLM, cmd: Command): Unit =
    cmd match {
      case Start(req) =>
        try start(m, req)
        catch {
          case e: IOException => finish(m, req, None, e)
          case NonFatal(e)    => finish(m, req, None, new IOException(e))
        }
      case Resume(req) =>
        if (req.easy != null) {
          req.lastActivityNs = System.nanoTime()
          curl.curl_easy_pause(req.easy, CURLPAUSE_CONT)
        }
      case Cancel(req) =>
        if (req.easy != null)
          finish(m, req, None, new IOException("Stream closed"))
    }

  private def setLong(easy: curl.CURL, opt: Int, value: Long): Unit =
    check(curl.curl_easy_setopt(easy, opt, value.toSize), opt)

  private def setPtr(easy: curl.CURL, opt: Int, value: Ptr[Byte]): Unit =
    check(curl.curl_easy_setopt(easy, opt, value), opt)

  private def check(res: CInt, opt: Int): Unit =
    if (res != CURLE_OK)
      throw new IOException(s"Cannot set libcurl option $opt (${curlError(res)})")

  private def bracketed(host: String): String =
    if (host.contains(":") && !host.startsWith("[")) s"[$host]" else host

  private def start(m: curl.CURLM, req: CurlRequest): Unit = {
    val easy = curl.curl_easy_init()
    if (easy == null)
      throw new IOException("Cannot initialize libcurl (curl_easy_init failed)")
    req.id = nextId
    nextId += 1
    req.easy = easy
    active(req.id) = req

    req.errorBuffer = stdlib.malloc(CURL_ERROR_SIZE.toCSize).asInstanceOf[Ptr[Byte]]
    !req.errorBuffer = 0.toByte

    Zone.acquire { implicit z =>
      // libcurl copies the strings it's passed, so these can be freed right after
      setPtr(easy, CURLOPT_URL, toCString(req.url.rawUrl))
      setPtr(easy, CURLOPT_ERRORBUFFER, req.errorBuffer)
      setLong(easy, CURLOPT_NOSIGNAL, 1L)
      setLong(easy, CURLOPT_FOLLOWLOCATION, 0L)
      setLong(easy, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_1_1)
      // coursier wants the bytes as sent, Content-Encoding included, like HttpURLConnection
      setLong(easy, CURLOPT_HTTP_CONTENT_DECODING, 0L)
      setLong(easy, CURLOPT_HTTP_TRANSFER_DECODING, 1L)
      if (req.connectTimeoutMs > 0)
        setLong(easy, CURLOPT_CONNECTTIMEOUT_MS, req.connectTimeoutMs.toLong)

      req.method match {
        case "GET"  =>
        case "HEAD" => setLong(easy, CURLOPT_NOBODY, 1L)
        case other  => setPtr(easy, CURLOPT_CUSTOMREQUEST, toCString(other))
      }

      for (body <- req.bodyOpt) {
        // The size has to be set first, libcurl copying that many bytes from the second option.
        // It is a curl_off_t, 64-bit like long on LP64 platforms.
        val ptr = alloc[Byte](math.max(body.length, 1))
        if (body.length > 0)
          string.memcpy(ptr, body.at(0), body.length.toCSize)
        setLong(easy, CURLOPT_POSTFIELDSIZE_LARGE, body.length.toLong)
        setPtr(easy, CURLOPT_COPYPOSTFIELDS, ptr)
        // Don't wait for a "100 Continue" before sending large bodies, HttpURLConnection doesn't
        req.headerList = curl.curl_slist_append(req.headerList, c"Expect:")
      }

      for (caFile <- req.caFileOpt)
        setPtr(easy, CURLOPT_CAINFO, toCString(caFile))

      // An empty proxy disables the proxy environment variables libcurl reads by default: the
      // proxy to use, if any, is coursier's call
      req.proxyOpt match {
        case Some(proxy) =>
          setPtr(easy, CURLOPT_PROXY, toCString(s"http://${bracketed(proxy.host)}:${proxy.port}"))
          setPtr(easy, CURLOPT_NOPROXY, toCString(""))
          setLong(easy, CURLOPT_SUPPRESS_CONNECT_HEADERS, 1L)
          setLong(easy, CURLOPT_HEADEROPT, CURLHEADER_SEPARATE)
          for (auth <- req.proxyAuthorizationOpt) {
            req.proxyHeaderList =
              curl.curl_slist_append(null, toCString(s"Proxy-Authorization: $auth"))
            setPtr(easy, CURLOPT_PROXYHEADER, req.proxyHeaderList)
          }
        case None =>
          setPtr(easy, CURLOPT_PROXY, toCString(""))
      }

      for ((name, value) <- req.headers) {
        // "Name:" would remove a header libcurl adds by itself, "Name;" sends an empty one
        val line = if (value.isEmpty) s"$name;" else s"$name: $value"
        req.headerList = curl.curl_slist_append(req.headerList, toCString(line))
      }
      if (req.headerList != null)
        setPtr(easy, CURLOPT_HTTPHEADER, req.headerList)

      val userData = idToPtr(req.id)
      setPtr(easy, CURLOPT_PRIVATE, userData)
      check(
        curl.curl_easy_setopt(easy, CURLOPT_WRITEFUNCTION, writeCallback),
        CURLOPT_WRITEFUNCTION
      )
      setPtr(easy, CURLOPT_WRITEDATA, userData)
      check(
        curl.curl_easy_setopt(easy, CURLOPT_HEADERFUNCTION, headerCallback),
        CURLOPT_HEADERFUNCTION
      )
      setPtr(easy, CURLOPT_HEADERDATA, userData)
    }

    req.lastActivityNs = System.nanoTime()
    val addRes = curl.curl_multi_add_handle(m, easy)
    if (addRes != 0)
      throw new IOException(
        s"Cannot start transfer of ${req.url.rawUrl} (${fromCString(curl.curl_multi_strerror(addRes))})"
      )
  }

  private def done(m: curl.CURLM, easy: curl.CURL, result: Int): Unit = {
    val idPtr = stackalloc[Ptr[Byte]]()
    !idPtr = null
    curl.curl_easy_getinfo(easy, CURLINFO_PRIVATE, idPtr)
    active.get(ptrToId(!idPtr)) match {
      case None => // already finished
      case Some(req) =>
        if (result == CURLE_OK || (result == CURLE_PARTIAL_FILE && !req.isChunked)) {
          // A body shorter than its Content-Length (CURLE_PARTIAL_FILE) is reported as a clean end
          // of stream by HttpURLConnection, which FileCacheResumeTests pins down. Do the same here.
          // A truncated chunked body is an error on both, though.
          val codePtr = stackalloc[CLong]()
          !codePtr = 0.toSize
          curl.curl_easy_getinfo(easy, CURLINFO_RESPONSE_CODE, codePtr)
          finish(m, req, Some((!codePtr).toInt), null)
        }
        else
          finish(m, req, None, error(req, result))
    }
  }

  private def connected(req: CurlRequest): Boolean = {
    val t = stackalloc[CLong]()
    !t = 0.toSize
    curl.curl_easy_getinfo(req.easy, CURLINFO_CONNECT_TIME_T, t)
    ((!t).toLong > 0L) || {
      !t = 0.toSize
      curl.curl_easy_getinfo(req.easy, CURLINFO_PRETRANSFER_TIME_T, t)
      (!t).toLong > 0L
    }
  }

  private def checkReadTimeouts(m: curl.CURLM): Unit = {
    val now = System.nanoTime()
    for (req <- active.values.toVector if req.easy != null && req.readTimeoutMs > 0)
      if (!req.connectedSeen) {
        if (connected(req)) {
          req.connectedSeen = true
          req.lastActivityNs = now
        }
      }
      else if (!req.isPaused && now - req.lastActivityNs > req.readTimeoutMs.toLong * 1000000L)
        finish(m, req, None, new SocketTimeoutException("Read timed out"))
  }

  private def error(req: CurlRequest, result: Int): IOException = {
    val detail = {
      val fromBuffer =
        if (req.errorBuffer == null) "" else fromCString(req.errorBuffer).trim
      if (fromBuffer.isEmpty) curlError(result) else fromBuffer
    }
    val host = req.url.parsedUri.getHost

    val connectCode = {
      val c = stackalloc[CLong]()
      !c = 0.toSize
      curl.curl_easy_getinfo(req.easy, CURLINFO_HTTP_CONNECTCODE, c)
      (!c).toInt
    }

    if (connectCode >= 300)
      req.proxyOpt match {
        case Some(proxy) =>
          val port = {
            val p = req.url.parsedUri.getPort
            if (p > 0) p else if (req.url.getProtocol == "https") 443 else 80
          }
          HttpConnection.proxyRefused(proxy, host, port, connectCode)
        case None =>
          new IOException(s"$detail (HTTP $connectCode)")
      }
    else
      result match {
        case CURLE_COULDNT_RESOLVE_HOST =>
          new UnknownHostException(s"$host ($detail)")
        case CURLE_COULDNT_RESOLVE_PROXY =>
          new UnknownHostException(s"${req.proxyOpt.fold(host)(_.host)} ($detail)")
        case CURLE_COULDNT_CONNECT | CURLE_PROXY =>
          new ConnectException(s"Cannot connect to ${req.url.rawUrl} ($detail)")
        case CURLE_OPERATION_TIMEDOUT =>
          // Matches the JDK messages, "connect timed out" being checked by
          // Downloader.isConnectFailure
          if (connected(req)) new SocketTimeoutException("Read timed out")
          else new SocketTimeoutException("connect timed out")
        case r if sslHandshakeErrors.contains(r) =>
          new SSLHandshakeException(s"TLS error with ${req.url.rawUrl}: $detail")
        case CURLE_SSL_SHUTDOWN_FAILED =>
          new SSLException(s"TLS error with ${req.url.rawUrl}: $detail")
        case CURLE_RECV_ERROR | CURLE_SEND_ERROR =>
          if (detail.contains("SSL") || detail.contains("TLS"))
            new SSLException(s"TLS error with ${req.url.rawUrl}: $detail")
          else
            new SocketException(detail)
        case CURLE_PARTIAL_FILE =>
          // same message as HttpURLConnection
          new IOException(s"Premature EOF ($detail)")
        case CURLE_GOT_NOTHING =>
          new SocketException(s"Unexpected end of file from server ($detail)")
        case _ =>
          new IOException(s"Error downloading ${req.url.rawUrl}: $detail (curl error $result)")
      }
  }

  /** Removes the transfer of `req` from the multi handle, and reports its outcome to its reader */
  private def finish(
    m: curl.CURLM,
    req: CurlRequest,
    codeOpt: Option[Int],
    error: IOException
  ): Unit = {
    if (req.easy != null) {
      curl.curl_multi_remove_handle(m, req.easy)
      curl.curl_easy_cleanup(req.easy)
      req.easy = null
    }
    if (req.headerList != null) {
      curl.curl_slist_free_all(req.headerList)
      req.headerList = null
    }
    if (req.proxyHeaderList != null) {
      curl.curl_slist_free_all(req.proxyHeaderList)
      req.proxyHeaderList = null
    }
    if (req.errorBuffer != null) {
      stdlib.free(req.errorBuffer)
      req.errorBuffer = null
    }
    active.remove(req.id)
    req.onDone(codeOpt, error)
  }
}
