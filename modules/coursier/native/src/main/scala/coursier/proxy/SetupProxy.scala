package coursier.proxy

import java.io.File
import java.net.URI
import java.nio.charset.{Charset, StandardCharsets}
import java.nio.file.Files

import coursier.core.compatibility.xmlParseSax
import coursier.util.SaxHandler

import scala.collection.mutable
import scala.util.Try

/** Scala Native counterpart of the `coursier.proxy.SetupProxy` Java class
  *
  * There's no `java.net.Authenticator` here: the HTTP client reads both the proxy address and its
  * credentials from the properties set by this class.
  */
object SetupProxy {

  /** Collects the text of the direct children of the `settings` / `proxies` / `proxy` elements */
  private final class Handler extends SaxHandler {
    private var path    = List.empty[String]
    private val text    = new StringBuilder
    private var current = Map.empty[String, String]
    val proxies         = new mutable.ListBuffer[Map[String, String]]

    private val proxyPath = List("proxy", "proxies", "settings")

    def startElement(tagName: String): Unit = {
      if (path == proxyPath)
        text.clear()
      path = tagName :: path
    }
    def characters(ch: Array[Char], start: Int, length: Int): Unit =
      if (path.drop(1) == proxyPath)
        text.appendAll(ch, start, length)
    def endElement(tagName: String): Unit = {
      if (path == proxyPath) {
        proxies += current
        current = Map.empty
      }
      else if (path.drop(1) == proxyPath)
        current += tagName -> text.result()
      path = path.drop(1)
    }
  }

  def setProxyProperties(
    address: String,
    username: String,
    password: String,
    nonProxyHosts: String
  ): Unit =
    if (address != null && address.nonEmpty) {
      val uri = new URI(address)
      if (uri.getScheme == null || uri.getHost == null)
        throw new IllegalArgumentException(
          s"Malformed proxy address '$address' (expected something like 'http://host:port')"
        )
      val port =
        if (uri.getPort >= 0) uri.getPort
        else if (uri.getScheme == "https") 443
        else 80
      setProxyProperties(
        uri.getScheme,
        uri.getHost,
        port.toString,
        username,
        password,
        nonProxyHosts,
        ""
      )
    }

  def setProxyProperties(
    protocol: String,
    host: String,
    port: String,
    username: String,
    password: String,
    nonProxyHosts: String,
    propertyPrefix: String
  ): Unit = {
    def set(name: String, value: String): Unit =
      if (value != null)
        for (scheme <- Seq("http", "https"))
          System.setProperty(s"$propertyPrefix$scheme.$name", value)

    // credentials are only sent if the proxy itself uses that protocol
    set("proxyProtocol", if (protocol == null) "https" else protocol)
    set("proxyHost", host)
    set("proxyPort", port)
    set("proxyUser", username)
    set("proxyPassword", password)
    // always http for this one
    if (nonProxyHosts != null)
      System.setProperty(s"${propertyPrefix}http.nonProxyHosts", nonProxyHosts)
  }

  private val encodingDeclaration =
    """^<\?xml\s[^>]*?encoding\s*=\s*["']([A-Za-z0-9._-]+)["']""".r

  /** The encoding of an XML document, from its byte order mark or its XML declaration
    *
    * Scala Native only supports a few encodings, use UTF-8 for the other ones.
    */
  private def xmlCharset(content: Array[Byte]): Charset = {
    def startsWith(bytes: Int*): Boolean =
      content.startsWith(bytes.map(_.toByte))
    if (startsWith(0xfe, 0xff) || startsWith(0xff, 0xfe)) StandardCharsets.UTF_16
    else
      encodingDeclaration
        .findFirstMatchIn(new String(content.take(256), StandardCharsets.ISO_8859_1))
        .flatMap(m => Try(Charset.forName(m.group(1))).toOption)
        .getOrElse(StandardCharsets.UTF_8)
  }

  def setupPropertiesFrom(m2Settings: File, propertyPrefix: String): Unit = {
    val content = Files.readAllBytes(m2Settings.toPath)
    val proxies = xmlParseSax(new String(content, xmlCharset(content)), new Handler).proxies
    for {
      proxy <- proxies
      if proxy.get("active").forall(_.equalsIgnoreCase("true"))
      host <- proxy.get("host")
    }
      setProxyProperties(
        proxy.get("protocol").orNull,
        host,
        proxy.get("port").orNull,
        proxy.get("username").orNull,
        proxy.get("password").orNull,
        proxy.get("nonProxyHosts").orNull,
        propertyPrefix
      )
  }

  def setupProperties(): Unit = {
    val m2Home = Option(System.getenv("CS_MAVEN_HOME"))
      .orElse(Option(System.getenv("MAVEN_HOME")))
      .orElse(Option(System.getProperty("cs.maven.home")))
      .orElse(Option(System.getProperty("maven.home")))
      .map(new File(_))
      .getOrElse(new File(System.getProperty("user.home"), ".m2"))
    val m2Settings = new File(m2Home, "settings.xml")
    if (m2Settings.isFile)
      setupPropertiesFrom(m2Settings, "")
  }

  /** Whether credentials were set for a proxy
    *
    * Nothing to set up here, unlike on the JVM.
    */
  def setupAuthenticator(): Boolean =
    Seq("http", "https").exists { scheme =>
      System.getProperty(s"$scheme.proxyHost") != null &&
      System.getProperty(s"$scheme.proxyUser") != null
    }

  def setup(): Boolean = {
    setupProperties()
    setupAuthenticator()
  }
}
