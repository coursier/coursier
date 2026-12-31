package coursier.cache.net

import java.net.{MalformedURLException, URI}

/** Scala Native counterpart of `java.net.URL`, restricted to what the cache needs: the protocols it
  * can actually talk (`http`, `https` and `file`), and enough of the shape of the JVM class for the
  * shared code to be written once.
  */
final class URL private (
  val getProtocol: String,
  val rawUrl: String,
  private val parsedUriOpt: Option[URI]
) {

  private def this(parsed: (String, String, Option[URI])) =
    this(parsed._1, parsed._2, parsed._3)

  def this(spec: String) =
    this(URL.parse(spec))

  /** Same as the `java.net.URL` constructor: a negative `port` stands for no port, `file` is the
    * path along with the query, if any, IPv6 addresses can be passed without brackets, and there's
    * no `//` if `host` is null or empty
    */
  def this(protocol: String, host: String, port: Int, file: String) =
    this(s"$protocol:${URL.authorityPrefix(host, port)}$file")

  private[net] lazy val parsedUri: URI =
    parsedUriOpt.getOrElse {
      try new URI(rawUrl)
      catch {
        case e: java.net.URISyntaxException =>
          throw new MalformedURLException(s"Malformed URL $rawUrl (${e.getMessage})")
      }
    }

  def getHost: String = parsedUri.getHost
  def getPort: Int    = parsedUri.getPort
  def getPath: String = parsedUri.getPath

  /** User info, as is in the URL - that is, not decoded, like `java.net.URL` does */
  def getUserInfo: String =
    if (getProtocol == "file")
      // the path of those may not be encoded, see URL.parse
      try new URI(rawUrl).getRawUserInfo
      catch {
        case _: java.net.URISyntaxException => null
      }
    else parsedUri.getRawUserInfo

  def getFile: String = {
    val q = parsedUri.getRawQuery
    val p = Option(parsedUri.getRawPath).getOrElse("")
    if (q == null) p else s"$p?$q"
  }

  def openConnection(): URLConnection =
    openConnection(null)

  def openConnection(proxy: Proxy): URLConnection =
    getProtocol match {
      case "http" | "https" => HttpConnection(this, Option(proxy))
      case "file"           => new FileConnection(this)
      case other =>
        throw new MalformedURLException(s"unknown protocol: $other")
    }

  def toURI: URI = new URI(rawUrl)

  def toExternalForm: String = rawUrl

  override def toString: String = rawUrl
  override def hashCode: Int    = rawUrl.hashCode
  override def equals(other: Any): Boolean = other match {
    case u: URL => u.rawUrl == rawUrl
    case _      => false
  }
}

object URL {

  private val supported = Set("http", "https", "file")

  def apply(s: String): URL =
    new URL(s)

  private def authorityPrefix(host: String, port: Int): String =
    if (host == null || host.isEmpty) ""
    else {
      val host0 = if (host.contains(":") && !host.startsWith("[")) s"[$host]" else host
      s"//$host0${if (port < 0) "" else s":$port"}"
    }

  private def parse(s: String): (String, String, Option[URI]) = {
    val idx = s.indexOf(':')
    if (idx <= 0)
      throw new MalformedURLException(s"no protocol: $s")
    val protocol = s.take(idx).toLowerCase(java.util.Locale.ROOT)
    if (!supported.contains(protocol))
      throw new MalformedURLException(s"unknown protocol: $protocol")
    // Validate http/https URI syntax eagerly so callers get MalformedURLException up front,
    // matching java.net.URL. Leave file: lenient to preserve legacy unencoded path support.
    val parsedUriOpt =
      if (protocol == "file") None
      else
        try Some(new URI(s))
        catch {
          case e: java.net.URISyntaxException =>
            throw new MalformedURLException(s"Malformed URL $s (${e.getMessage})")
        }
    (protocol, s, parsedUriOpt)
  }

}
