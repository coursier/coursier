package coursier.cache

import java.io.InputStream
import java.net._
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale
import java.util.regex.Pattern

import coursier.core.Authentication
import coursier.credentials.DirectCredentials
import javax.net.ssl.{HostnameVerifier, HttpsURLConnection, SSLSocketFactory}

import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.util.Try
import scala.util.control.NonFatal

object CacheUrl {

  private def userAgentVersion = "2.1"
  private def userAgentContact = "https://github.com/coursier"

  /** The `User-Agent` for one of coursier's own product names.
    *
    * The product name stays the same whatever coursier is doing - repositories ask for a stable,
    * tool-specific one - so anything worth telling them goes in the comment, as extra tokens after
    * the contact. See `FileCache#withUserAgent` for the format.
    */
  private[coursier] def userAgent(product: String, comments: String*): String = {
    val comment = (s"+$userAgentContact" +: comments).mkString("; ")
    s"$product/$userAgentVersion ($comment)"
  }

  /** Comment tokens that describe the run itself, whatever coursier is doing in it.
    *
    * A build machine hammering a repository is worth telling apart from someone at a prompt, and
    * every CI provider coursier cares about sets `CI`.
    */
  private def ambientComments: Seq[String] =
    if (System.getenv("CI") == null) Nil else Seq("ci")

  /** coursier's own `User-Agent`, with comment tokens describing what this run is doing.
    *
    * The `coursier.http.agent` Java property overrides it outright, comments included.
    */
  private[coursier] def coursierUserAgent(comments: String*): String =
    sys.props.getOrElse(
      "coursier.http.agent",
      userAgent("Coursier", ambientComments ++ comments: _*)
    )

  /** The `User-Agent` sent for callers that don't set one of their own.
    *
    * Overridden by the `coursier.http.agent` Java property. Tools embedding coursier should rather
    * send an agent naming themselves and a contact - see `FileCache#withUserAgent` for the format
    * repositories ask for.
    */
  private[coursier] val defaultUserAgent: String =
    coursierUserAgent()

  private val handlerClsCache = new ConcurrentHashMap[String, Option[URLStreamHandler]]

  private def handlerFor(url: String, classLoaders: Seq[ClassLoader]): Option[URLStreamHandler] = {
    val protocol = url.takeWhile(_ != ':')

    // Extra class loaders can provide protocol handlers that a previous lookup without
    // them would have missed. Skip the protocol-only cache in that case.
    if (classLoaders.isEmpty)
      Option(handlerClsCache.get(protocol)) match {
        case Some(handlerOpt) => handlerOpt
        case None =>
          val handlerOpt = lookupHandler(protocol, classLoaders)
          val prevOpt    = Option(handlerClsCache.putIfAbsent(protocol, handlerOpt))
          prevOpt.getOrElse(handlerOpt)
      }
    else
      lookupHandler(protocol, classLoaders).orElse(
        Option(handlerClsCache.get(protocol)).flatten
      )
  }

  private def lookupHandler(
    protocol: String,
    classLoaders: Seq[ClassLoader]
  ): Option[URLStreamHandler] = {
    val clsName = List(
      "coursier",
      "cache",
      "protocol",
      s"${protocol.capitalize}Handler"
    ).mkString(".")

    def clsOpt(loader: ClassLoader): Option[Class[_]] =
      try Some(Class.forName(clsName, false, loader))
      catch {
        case _: ClassNotFoundException =>
          None
      }

    val clsOpt0: Option[Class[_]] = {
      val allLoaders = classLoaders.iterator ++ Iterator(
        Thread.currentThread().getContextClassLoader,
        getClass.getClassLoader
      )
      allLoaders
        .flatMap(clsOpt(_).iterator)
        .find(_ => true)
    }

    def printError(e: Exception): Unit =
      scala.Console.err.println(
        s"Cannot instantiate $clsName: " +
          e +
          Option(e.getMessage).fold("")(" (" + _ + ")")
      )

    val handlerFactoryOpt = clsOpt0.flatMap {
      cls =>
        try Some(
            cls.getDeclaredConstructor().newInstance().asInstanceOf[URLStreamHandlerFactory]
          )
        catch {
          case e: InstantiationException =>
            printError(e)
            None
          case e: IllegalAccessException =>
            printError(e)
            None
          case e: ClassCastException =>
            printError(e)
            None
        }
    }

    handlerFactoryOpt.flatMap {
      factory =>
        try Some(factory.createURLStreamHandler(protocol))
        catch {
          case NonFatal(e) =>
            scala.Console.err.println(
              s"Cannot get handler for $protocol from $clsName: " +
                e.toString +
                Option(e.getMessage).fold("")(" (" + _ + ")")
            )
            None
        }
    }
  }

  /** Returns a `java.net.URL` for `s`, possibly using the custom protocol handlers found under the
    * `coursier.cache.protocol` namespace.
    *
    * E.g. URL `"test://abc.com/foo"`, having protocol `"test"`, can be handled by a
    * `URLStreamHandler` named `coursier.cache.protocol.TestHandler` (protocol name gets
    * capitalized, and suffixed with `Handler` to get the class name).
    *
    * @param s
    * @param classLoaders:
    *   class loaders to load custom protocol handlers from
    * @return
    */
  def url(s: String, classLoaders: Seq[ClassLoader]): URL =
    new URL(null, s, handlerFor(s, classLoaders).orNull)

  def url(s: String): URL =
    new URL(null, s, handlerFor(s, Nil).orNull)

  @deprecated("Use coursier.core.Authentication.basicAuthenticationEncode", "2.0.0-RC3")
  private[coursier] def basicAuthenticationEncode(user: String, password: String): String =
    Base64.getEncoder.encodeToString(
      s"$user:$password".getBytes(StandardCharsets.UTF_8)
    )

  private def partialContentResponseCode        = 206
  private def invalidPartialContentResponseCode = 416

  /** The HTTP response codes worth sending the request again for, later
    *
    * The same as curl's `--retry`: a request timeout, a rate limit, and the 5xx that say that the
    * server, or a proxy or CDN in front of it, is down, overloaded, or too slow, rather than that
    * it can't handle the request at all (like a 501 or a 505 do).
    */
  private[cache] val retryableResponseCodes: Set[Int] =
    Set(408, 429, 500, 502, 503, 504, 522, 524)

  /** The timeout in milliseconds, as the `int` `URLConnection` wants (which a long enough duration
    * would otherwise overflow into a negative value it rejects)
    */
  private def timeoutMillis(timeout: FiniteDuration): Int =
    if (timeout.toMillis > Int.MaxValue.toLong) Int.MaxValue
    else timeout.toMillis.toInt

  private def initialize(
    conn: URLConnection,
    authentication: Option[Authentication],
    sslSocketFactoryOpt: Option[SSLSocketFactory],
    hostnameVerifierOpt: Option[HostnameVerifier],
    method: String,
    connectTimeout: Option[FiniteDuration],
    readTimeout: Option[FiniteDuration],
    userAgentOpt: Option[String]
  ): Unit = {

    // Without these, a connection that stops answering - dropped by a NAT or a load balancer,
    // say - blocks the thread reading it until the JVM exits: nothing above ever sees an
    // exception, so nothing retries or fails. Note the read timeout applies to each individual
    // read, not to the download as a whole, so it doesn't limit how long a large artifact may
    // take to fetch.
    for (timeout <- connectTimeout)
      conn.setConnectTimeout(timeoutMillis(timeout))
    for (timeout <- readTimeout)
      conn.setReadTimeout(timeoutMillis(timeout))

    conn match {
      case conn0: HttpURLConnection =>
        if (method != "GET")
          conn0.setRequestMethod(method)

        // handling those ourselves, so that we can update credentials upon redirection
        conn0.setInstanceFollowRedirects(false)

        // Early in the development of coursier, I ran into some repositories (Sonatype ones?) not
        // returning the same content for user agent "Java/…".
        conn0.setRequestProperty("User-Agent", userAgentOpt.getOrElse(defaultUserAgent))
        // Some remote repositories (AWS CodeArtifact) return a "false" 404 if maven-metadata.xml is requested
        // with default Accept header Java sets for HttpUrlConnection
        conn0.setRequestProperty("Accept", "*/*")

        conn0 match {
          case conn1: HttpsURLConnection =>
            for (f <- sslSocketFactoryOpt)
              conn1.setSSLSocketFactory(f)

            for (v <- hostnameVerifierOpt)
              conn1.setHostnameVerifier(v)

          case _ =>
        }

      case _ =>
    }

    for (auth <- authentication)
      conn match {
        case authenticated: AuthenticatedURLConnection =>
          authenticated.authenticate(auth)
        case conn0: HttpURLConnection =>
          for ((k, v) <- auth.allHttpHeaders)
            conn0.setRequestProperty(k, v)
        case _ =>
        // FIXME Authentication is ignored
      }
  }

  private def redirectTo(conn: URLConnection): Option[String] =
    conn match {
      case conn0: HttpURLConnection =>
        val c = conn0.getResponseCode
        if (c == 301 || c == 302 || c == 303 || c == 304 || c == 307 || c == 308)
          Option(conn0.getHeaderField("Location"))
        else
          None
      case _ =>
        None
    }

  private def redirect(
    url: String,
    conn: URLConnection,
    followHttpToHttpsRedirections: Boolean,
    followHttpsToHttpRedirections: Boolean
  ): Option[String] =
    redirectTo(conn)
      .map { loc =>
        new URI(url).resolve(loc).toASCIIString
      }
      .filter { target =>
        val isHttp  = url.startsWith("http://")
        val isHttps = url.startsWith("https://")

        val redirToHttp  = target.startsWith("http://")
        val redirToHttps = target.startsWith("https://")

        (isHttp && redirToHttp) ||
        (isHttps && redirToHttps) ||
        (followHttpToHttpsRedirections && isHttp && redirToHttps) ||
        (followHttpsToHttpRedirections && isHttps && redirToHttp)
      }

  /** Sends a `Range` request if part of the file is already there, and checks the response
    *
    * @return
    *   `None` if no range was asked for, `Some(true)` if the download needs to start over (416, or
    *   206 not starting where the part already downloaded ends), `Some(false)` otherwise
    */
  private def rangeResOpt(conn: URLConnection, alreadyDownloaded: Long): Option[Boolean] =
    if (alreadyDownloaded > 0L)
      conn match {
        case conn0: HttpURLConnection =>
          conn0.setRequestProperty("Range", s"bytes=$alreadyDownloaded-")

          val startOver = {
            val code = conn0.getResponseCode
            // a 416 means the part already downloaded doesn't fit in what the server has
            code == invalidPartialContentResponseCode ||
            (code == partialContentResponseCode && !isExpectedRange(conn0, alreadyDownloaded))
          }

          Some(startOver)
        case _ =>
          None
      }
    else
      None

  private def isExpectedRange(conn: URLConnection, alreadyDownloaded: Long): Boolean =
    Option(conn.getHeaderField("Content-Range"))
      .exists(_.trim.startsWith(s"bytes $alreadyDownloaded-"))

  /** Whether the response is a 4xx we may be able to get past by authenticating
    *
    * The retryable ones (408 and 429) are excluded: they mean the server timed out waiting for our
    * request, or is rate limiting us, not that we need credentials. Re-issuing the request with
    * authentication only adds a request against a server that just asked us to slow down, and it
    * happens right away, without any of the backoff the retry loop would apply.
    */
  private def maybeNeedsAuthentication(conn: URLConnection): Boolean =
    responseCode(conn).exists(c => c / 100 == 4 && !retryableResponseCodes(c))

  @deprecated("Create a ConnectionBuilder() and call connection() on it instead", "2.0.0")
  def urlConnection(
    url0: String,
    authentication: Option[Authentication],
    followHttpToHttpsRedirections: Boolean = false,
    followHttpsToHttpRedirections: Boolean = false,
    credentials: Seq[DirectCredentials] = Nil,
    sslSocketFactoryOpt: Option[SSLSocketFactory] = None,
    hostnameVerifierOpt: Option[HostnameVerifier] = None,
    method: String = "GET",
    maxRedirectionsOpt: Option[Int] = Some(20)
  ): URLConnection =
    ConnectionBuilder(
      url0,
      authentication,
      0L,
      followHttpToHttpsRedirections,
      followHttpsToHttpRedirections,
      credentials,
      sslSocketFactoryOpt,
      hostnameVerifierOpt,
      method,
      maxRedirectionsOpt = maxRedirectionsOpt,
      None,
      Nil
    ).connection()

  /** Where `COURSIER_HTTP_DEBUG` sends its lines: stderr when it is set, nowhere otherwise.
    *
    * These lines are the only way to see what coursier does on the wire from the CLI - which URLs
    * are requested, what the server answers, and whether credentials were attached and where they
    * came from. Passwords never appear in them.
    */
  private[coursier] lazy val defaultHttpDebug: Option[String => Unit] =
    if (CacheDefaults.httpDebug) Some(s => System.err.println("[coursier http] " + s))
    else None

  private def quoted(s: String): String =
    "\"" + s + "\""

  private def describeAuth(auth: Authentication): String = {
    val what = auth.userOpt.filter(_.nonEmpty) match {
      case Some(user) =>
        s"credentials for user $user"
      case None if auth.httpHeaders.nonEmpty || auth.byNameHttpHeaders.nonEmpty =>
        "custom HTTP headers"
      case None =>
        "credentials"
    }
    what + auth.realmOpt.fold("")(r => s" (realm ${quoted(r)})")
  }

  /** How the request about to be sent is authenticated, for the debug output
    *
    * Credentials read from files or the environment are "optional": they are held back until the
    * server challenges the request, which is worth spelling out, as that first anonymous request is
    * what people see when they capture traffic.
    */
  private def describeRequestAuth(
    authentication: Option[Authentication],
    sent: Option[Authentication],
    authRealm: Option[String]
  ): String =
    (authentication, sent) match {
      case (None, _) =>
        "no credentials"
      case (Some(auth), Some(_)) =>
        describeAuth(auth)
      case (Some(auth), None) if auth.optional =>
        s"${describeAuth(auth)} withheld until the server asks for them"
      case (Some(auth), None) =>
        val realm = authRealm.fold("unknown")(r => quoted(r))
        s"${describeAuth(auth)} withheld, the server realm ($realm) does not match"
    }

  private def wwwAuthenticate(conn: URLConnection): Option[String] =
    conn match {
      case conn0: HttpURLConnection => Option(conn0.getHeaderField("WWW-Authenticate"))
      case _                        => None
    }

  private def givingUpMessage(
    url: String,
    authentication: Option[Authentication],
    realmOpt: Option[String],
    autoCredentials: Seq[DirectCredentials]
  ): String =
    authentication match {
      case Some(auth) =>
        s"$url: ${describeAuth(auth)} rejected, giving up"
      case None =>
        val host   = Try(new URI(url)).toOption.flatMap(u => Option(u.getHost)).getOrElse("?")
        val realm  = realmOpt.fold("no realm in the response")(r => s"realm ${quoted(r)}")
        val isHttp = url.startsWith("http://")
        val known = autoCredentials
          .map { c =>
            // over HTTP, these can't match whatever their host, which is easy to miss now that
            // credentials are HTTPS-only by default
            val httpsOnlyHint =
              if (isHttp && c.httpsOnly && (c.anyHost || !c.host.contains("://"))) " (HTTPS only)"
              else ""
            val host = if (c.anyHost) "any host" else c.host
            host + c.realm.fold("")(r => s"($r)") + httpsOnlyHint
          }
          .distinct
        val configured =
          if (known.isEmpty) "no credentials are configured"
          else s"credentials are configured for: ${known.mkString(", ")}"
        s"$url: no credentials match host $host ($realm), $configured, giving up"
    }

  private[cache] final case class Args(
    initialUrl: String,
    url0: String,
    authentication: Option[Authentication],
    alreadyDownloaded: Long,
    followHttpToHttpsRedirections: Boolean,
    followHttpsToHttpRedirections: Boolean,
    autoCredentials: Seq[DirectCredentials],
    sslSocketFactoryOpt: Option[SSLSocketFactory],
    hostnameVerifierOpt: Option[HostnameVerifier],
    proxyOpt: Option[Proxy],
    method: String,
    authRealm: Option[String],
    redirectionCount: Int,
    maxRedirectionsOpt: Option[Int],
    classLoaders: Seq[ClassLoader],
    connectTimeout: Option[FiniteDuration] = CacheDefaults.connectTimeout,
    readTimeout: Option[FiniteDuration] = CacheDefaults.readTimeout,
    userAgentOpt: Option[String] = None,
    httpDebugOpt: Option[String => Unit] = CacheUrl.defaultHttpDebug
  )

  @deprecated(
    "Create a ConnectionBuilder() and call connectionMaybePartial() on it instead",
    "2.0.0"
  )
  def urlConnectionMaybePartial(
    url0: String,
    authentication: Option[Authentication],
    alreadyDownloaded: Long,
    followHttpToHttpsRedirections: Boolean,
    followHttpsToHttpRedirections: Boolean,
    autoCredentials: Seq[DirectCredentials],
    sslSocketFactoryOpt: Option[SSLSocketFactory],
    hostnameVerifierOpt: Option[HostnameVerifier],
    method: String,
    maxRedirectionsOpt: Option[Int]
  ): (URLConnection, Boolean) =
    ConnectionBuilder(
      url0,
      authentication,
      alreadyDownloaded,
      followHttpToHttpsRedirections,
      followHttpsToHttpRedirections,
      autoCredentials,
      sslSocketFactoryOpt,
      hostnameVerifierOpt,
      method,
      maxRedirectionsOpt,
      None,
      Nil
    ).connectionMaybePartial()

  @tailrec
  private[cache] def urlConnectionMaybePartial(args: Args): (URLConnection, Boolean) = {

    import args._

    var conn: URLConnection = null

    val res: Either[Args, (URLConnection, Boolean)] =
      try {
        conn = {
          val jnUrl = url(url0, args.classLoaders)
          proxyOpt match {
            case None        => jnUrl.openConnection()
            case Some(proxy) => jnUrl.openConnection(proxy)
          }
        }
        val authOpt = authentication.filter { a =>
          a.realmOpt.forall(authRealm.contains) &&
          !a.optional
        }
        for (log <- httpDebugOpt)
          log(s"$method $url0 (${describeRequestAuth(authentication, authOpt, authRealm)})")
        initialize(
          conn,
          authOpt,
          sslSocketFactoryOpt,
          hostnameVerifierOpt,
          method,
          connectTimeout,
          readTimeout,
          userAgentOpt
        )

        val rangeResOpt0 = rangeResOpt(conn, alreadyDownloaded)

        for (log <- httpDebugOpt; code <- responseCode(conn))
          log(
            s"HTTP $code for $url0" +
              wwwAuthenticate(conn).fold("")(v => s" (WWW-Authenticate: $v)")
          )

        rangeResOpt0 match {
          case Some(true) =>
            closeConn(conn)
            Left(args.copy(alreadyDownloaded = 0L))
          case _ =>
            // Only append to what was already downloaded if the server did send us the rest of
            // it. A server ignoring the Range header answers a 200 with the whole content, which
            // overwrites the part already there.
            // (a 206 here starts where expected, rangeResOpt0 would be Some(true) otherwise)
            val partialDownload = rangeResOpt0.contains(false) &&
              responseCode(conn).contains(partialContentResponseCode)
            val redirectOpt =
              redirect(url0, conn, followHttpToHttpsRedirections, followHttpsToHttpRedirections)

            redirectOpt match {
              case Some(loc) =>
                closeConn(conn)

                if (maxRedirectionsOpt.exists(_ <= redirectionCount))
                  throw new Exception(
                    s"Too many redirections for $initialUrl (more than $redirectionCount redirections)"
                  )
                else {
                  // should we do the reverse here (keep authentication only if we get nothing from autoCredentials)?
                  // or make that configurable?
                  val newAuthOpt = authentication
                    .filter { auth =>
                      auth.passOnRedirect &&
                      (loc.startsWith("https://") || (loc.startsWith("http://") && !auth.httpsOnly))
                    }
                    .orElse {
                      autoCredentials
                        .find(_.autoMatches(loc, None))
                        .map(_.authentication)
                    }
                  for (log <- httpDebugOpt)
                    log(s"following redirection to $loc")
                  Left(
                    args.copy(
                      url0 = loc,
                      authentication = newAuthOpt,
                      authRealm = None,
                      redirectionCount = redirectionCount + 1
                    )
                  )
                }
              case None =>
                if (maybeNeedsAuthentication(conn)) {
                  val realmOpt = realm(conn)
                  // The server just asked for credentials, so the ones we pick up here are sent
                  // right away rather than held back until a challenge - that would only add
                  // an anonymous round trip.
                  val authentication0 = authentication
                    .map(_.copy(optional = false))
                    .orElse(
                      autoCredentials
                        .find(_.autoMatches(url0, realmOpt))
                        .map(_.authentication.copy(optional = false))
                    )
                  // Nothing to retry with: same credentials as before (none, or ones the server
                  // has already seen along with its realm) would only repeat the same request.
                  val nothingLeftToTry =
                    authentication0 == authentication &&
                    (authentication.isEmpty || realmOpt.forall(authRealm.contains))
                  if (nothingLeftToTry) {
                    // any 4xx lands here, and a 404 has nothing to do with credentials
                    val wasChallenged = realmOpt.nonEmpty || responseCode(conn).contains(401)
                    for (log <- httpDebugOpt if wasChallenged)
                      log(givingUpMessage(url0, authentication, realmOpt, autoCredentials))
                    Right((conn, partialDownload))
                  }
                  else {
                    closeConn(conn)
                    for (log <- httpDebugOpt; auth <- authentication0)
                      log(
                        if (authentication0 == authentication)
                          s"retrying $url0 now that the realm is known"
                        else
                          s"retrying $url0 with ${describeAuth(auth)}"
                      )

                    if (maxRedirectionsOpt.exists(_ <= redirectionCount))
                      throw new Exception(
                        s"Too many redirections for $initialUrl (more than $redirectionCount redirections)"
                      )
                    else
                      Left(
                        args.copy(
                          authentication = authentication0,
                          authRealm = realmOpt,
                          redirectionCount = redirectionCount + 1
                        )
                      )
                  }
                }
                else
                  Right((conn, partialDownload))
            }
        }
      }
      catch {
        case NonFatal(e) =>
          for (log <- httpDebugOpt)
            log(s"$method $url0 failed: $e")
          if (conn != null)
            closeConn(conn)
          if (url0 != initialUrl)
            e.addSuppressed(new RedirectTargetFailed(url0))
          throw e
      }

    res match {
      case Left(newArgs) =>
        urlConnectionMaybePartial(newArgs)
      case Right(ret) =>
        ret
    }
  }

  /** Attached to what a request throws when it failed after being redirected, to `url`
    *
    * Kept apart from the exception itself, whose type the retries go by: what it adds is that the
    * failure is about where the request was redirected to, rather than about the host it was sent
    * to - a repository whose CDN is down still answers us, and isn't to be found unreachable for
    * it.
    */
  private[cache] final class RedirectTargetFailed(val url: String)
      extends Exception(s"after a redirection to $url", null, false, false)

  private[cache] def failedAfterRedirect(e: Throwable): Boolean =
    e.getSuppressed.exists {
      case _: RedirectTargetFailed => true
      case _                       => false
    }

  def responseCode(conn: URLConnection): Option[Int] =
    conn match {
      case conn0: HttpURLConnection =>
        Some(conn0.getResponseCode)
      case _ =>
        None
    }

  private[coursier] object BasicRealm {
    private val BasicAuthBase = (
      "(?i)" + // case-insensitive, the response might be BASIC realm=
        "^" +
        Pattern.quote("Basic") +
        " +(.*)" + // skip spaces and then take everything
        "$"
    ).r

    private val Param = (
      "\\s*(\\S+?)" + Pattern.quote("=\"") +
        "([^" + Pattern.quote("\"") + "]*)" +
        Pattern.quote("\"") +
        "\\s*" +  // skip any trailing spaces
        "(?:,|$)" // either we're at the end or we have a trailing comma
    ).r

    /* Extracting the realm from lines such as:

    Basic realm="Sonatype Nexus Repository Manager"
    Basic realm="SomeRealm", charset="UTF-8"
    BASIC charset="UTF-8", realm="SomeRealm"

    see https://tools.ietf.org/html/rfc7617#section-2.1

    Currently only "realm" and "charset" are defined, but additional challenge parameters are
    "reserved for future use".

     */

    def unapply(wwwAuthenticate: String): Option[String] =
      wwwAuthenticate match {
        case BasicAuthBase(basicAuthLine) =>
          Param.findAllMatchIn(basicAuthLine)
            .map(mobj => mobj.group(1).toLowerCase(Locale.ROOT) -> mobj.group(2))
            .collectFirst { case ("realm", realm) => realm }

        case _ =>
          None
      }
  }

  def realm(conn: URLConnection): Option[String] =
    conn match {
      case conn0: HttpURLConnection =>
        Option(conn0.getHeaderField("WWW-Authenticate")).collect {
          case BasicRealm(realm) => realm
        }
      case _ =>
        None
    }

  /** The largest body [[closeConn]] reads to its end, so that the connection can be reused */
  private val maxDrainedBodyLength = 64 * 1024

  /** Reads what is left of `is`, stopping past `maxBytes` */
  private def drain(is: InputStream, maxBytes: Int): Unit = {
    val buf  = new Array[Byte](8192)
    var left = maxBytes
    var n    = 0
    while (n >= 0 && left >= 0) {
      n = is.read(buf, 0, math.min(buf.length, left + 1))
      if (n > 0)
        left -= n
    }
  }

  private[coursier] def closeConn(conn: URLConnection): Unit = {
    // A response we're not going to read the body of - a 404 from a repository that doesn't have
    // what we asked for, above all, or a redirection - still comes with a small one. Closing it
    // unread only lets HttpURLConnection reuse the connection if it can skip what is left without
    // blocking, which for a chunked body over TLS (what Maven Central sends along a 404) it
    // practically never can: it closes the connection instead, and the next request to that host
    // pays for a new TCP and TLS handshake. So such bodies are read to their end, if they're small
    // enough.
    // The body of a successful response is left alone: either it was read already, or we're giving
    // up on it midway (because of a read timeout, say), and it can be as large as an artifact. So is
    // the one of a 5xx: the server is in trouble, so it may well be slow to send it, and we're going
    // to pause before asking it anything again anyway.
    val drainBody = conn match {
      case conn0: HttpURLConnection =>
        Try(conn0.getResponseCode).toOption.exists(code => code >= 300 && code < 500)
      case _ =>
        false
    }
    def close(is: InputStream): Unit = {
      if (drainBody)
        Try(drain(is, maxDrainedBodyLength))
      is.close()
    }
    Try(conn.getInputStream).toOption.filter(_ != null).foreach(close)
    conn match {
      case conn0: HttpURLConnection =>
        Try(conn0.getErrorStream).toOption.filter(_ != null).foreach(close)
        conn0.disconnect()
      case _ =>
    }
  }

  // seems there's no way to pass proxy authentication per connection…
  // see https://stackoverflow.com/questions/34877470/basic-proxy-authentication-for-https-urls-returns-http-1-0-407-proxy-authenticat
  @deprecated("Use coursier.proxy.SetupProxy.setup() instead", "2.1.0-M7")
  def setupProxyAuth(credentials: Map[(String, String, String), (String, String)]): Unit = {
    Authenticator.setDefault(
      new Authenticator {
        override def getPasswordAuthentication = {
          val key = (getRequestingProtocol, getRequestingHost, getRequestingPort.toString)
          credentials.get(key) match {
            case None =>
              super.getPasswordAuthentication
            case Some((user, password)) =>
              new PasswordAuthentication(user, password.toCharArray)
          }
        }
      }
    )
    // Allow Basic auth for proxy tunnels (disabled by default by the JDK) only if we have
    // proxy credentials
    if (
      credentials.nonEmpty && System.getProperty("jdk.http.auth.tunneling.disabledSchemes") == null
    )
      System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "")
  }

  @deprecated("Use coursier.proxy.SetupProxy.setup() instead", "2.1.0-M7")
  def setupProxyAuth(): Unit = {
    def authOpt(scheme: String): Option[((String, String, String), (String, String))] =
      for {
        host     <- sys.props.get(s"$scheme.proxyHost")
        port     <- sys.props.get(s"$scheme.proxyPort")
        user     <- sys.props.get(s"$scheme.proxyUser")
        password <- sys.props.get(s"$scheme.proxyPassword")
      } yield (scheme, host, port) -> (user, password)
    val httpAuthOpt  = authOpt("http")
    val httpsAuthOpt = authOpt("https")
    val map          = (httpAuthOpt.iterator ++ httpsAuthOpt.iterator).toMap
    if (map.nonEmpty)
      setupProxyAuth(map)
  }

  def disableProxyAuth(): Unit =
    Authenticator.setDefault(null)

}
