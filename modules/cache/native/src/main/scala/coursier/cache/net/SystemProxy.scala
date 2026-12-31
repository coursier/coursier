package coursier.cache.net

import java.nio.charset.StandardCharsets
import java.util.{Base64, Locale}

/** A proxy set via Java properties
  *
  * @param authorization
  *   value of the `Proxy-Authorization` header to send to it, if any
  */
private[cache] final case class SystemProxy(proxy: Proxy, authorization: Option[String])

/** Reads the proxy to use from the standard Java properties, as `java.net` does on the JVM:
  * `http.proxyHost`, `http.proxyPort`, their `https.*` counterparts, and `http.nonProxyHosts`.
  *
  * Credentials are read from the non-standard properties that `coursier.proxy.SetupProxy` uses.
  */
private[cache] object SystemProxy {

  // these are always excluded on the JVM, unless http.nonProxyHosts is empty
  private val defaultNonProxyHosts = "localhost|127.*|[::1]|0.0.0.0|[::0]"

  def find(url: URL): Option[SystemProxy] =
    find(url, key => Option(System.getProperty(key)))

  def find(url: URL, property: String => Option[String]): Option[SystemProxy] =
    url.getProtocol match {
      case scheme @ ("http" | "https") =>
        for {
          host <- property(s"$scheme.proxyHost").filter(_.nonEmpty)
          if !isExcluded(url.getHost, property("http.nonProxyHosts"))
        } yield {
          val proxy = Proxy(host, port(scheme, property))
          SystemProxy(proxy, credentials(proxy, property).map(basic))
        }
      case _ => None
    }

  private def port(scheme: String, property: String => Option[String]): Int =
    property(s"$scheme.proxyPort")
      .flatMap(_.trim.toIntOption)
      .getOrElse(if (scheme == "https") 443 else 80)

  /** Credentials for `proxy`, if some were set for that very host and port
    *
    * Proxies are always connected to in clear. So like on the JVM, credentials are only used if the
    * `proxyProtocol` property set alongside them says it's fine to send them over HTTP. Beware that
    * the default for that property differs between `http` and `https`.
    */
  private def credentials(
    proxy: Proxy,
    property: String => Option[String]
  ): Option[(String, String)] =
    Seq("http", "https").iterator
      .flatMap { scheme =>
        for {
          user <- property(s"$scheme.proxyUser")
          if property(s"$scheme.proxyProtocol").getOrElse(scheme) == "http"
          if property(s"$scheme.proxyHost").contains(proxy.host)
          if port(scheme, property) == proxy.port
        } yield (user, property(s"$scheme.proxyPassword").getOrElse(""))
      }
      .find(_ => true)

  private def basic(credentials: (String, String)): String = {
    val (user, password) = credentials
    val bytes            = s"$user:$password".getBytes(StandardCharsets.UTF_8)
    "Basic " + Base64.getEncoder.encodeToString(bytes)
  }

  private def isExcluded(host: String, nonProxyHosts: Option[String]): Boolean = {
    val patterns = nonProxyHosts match {
      case None        => defaultNonProxyHosts
      case Some("")    => ""
      case Some(value) => value + "|" + defaultNonProxyHosts
    }
    val host0 = Option(host).getOrElse("").toLowerCase(Locale.ROOT)
    patterns.toLowerCase(Locale.ROOT).split('|').filter(_.nonEmpty).exists(matches(_, host0))
  }

  /** Wildcards are only supported at the start and at the end of patterns */
  private def matches(pattern: String, host: String): Boolean = {
    val anyStart = pattern.startsWith("*")
    val anyEnd   = pattern.endsWith("*")
    val value    = pattern.stripPrefix("*").stripSuffix("*")
    if (anyStart && anyEnd) host.contains(value)
    else if (anyStart) host.endsWith(value)
    else if (anyEnd) host.startsWith(value)
    else host == value
  }
}
