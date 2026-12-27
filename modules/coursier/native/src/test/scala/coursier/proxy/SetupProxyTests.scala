package coursier.proxy

import java.nio.charset.{Charset, StandardCharsets}
import java.nio.file.Files

import utest._

object SetupProxyTests extends TestSuite {

  // Goes through a prefix, not to change the actual proxy properties
  private val prefix = "setup-proxy-tests."

  private def fromSettings(
    content: String,
    charset: Charset = StandardCharsets.UTF_8
  ): Map[String, String] = {
    val f = Files.createTempFile("coursier-settings", ".xml")
    try {
      Files.write(f, content.getBytes(charset))
      SetupProxy.setupPropertiesFrom(f.toFile, prefix)
      val res = sys.props.toMap.collect {
        case (k, v) if k.startsWith(prefix) => k.stripPrefix(prefix) -> v
      }
      res.keys.foreach(k => System.clearProperty(prefix + k))
      res
    }
    finally Files.delete(f)
  }

  val tests = Tests {
    test("settings") {
      val res = fromSettings(
        """<?xml version="1.0" encoding="UTF-8"?>
          |<settings>
          |  <servers><proxy><host>nope</host></proxy></servers>
          |  <proxies>
          |    <proxy>
          |      <active>false</active>
          |      <host>inactive</host>
          |    </proxy>
          |    <proxy>
          |      <id>corp</id>
          |      <protocol>http</protocol>
          |      <host>proxy.corp.com</host>
          |      <port>3128</port>
          |      <username>user</username>
          |      <password>a&amp;b</password>
          |      <nonProxyHosts>localhost|*.corp.com</nonProxyHosts>
          |    </proxy>
          |  </proxies>
          |</settings>
          |""".stripMargin
      )
      val expected = Seq("http", "https").flatMap { scheme =>
        Seq(
          s"$scheme.proxyProtocol" -> "http",
          s"$scheme.proxyHost"     -> "proxy.corp.com",
          s"$scheme.proxyPort"     -> "3128",
          s"$scheme.proxyUser"     -> "user",
          s"$scheme.proxyPassword" -> "a&b"
        )
      }.toMap + ("http.nonProxyHosts" -> "localhost|*.corp.com")
      assert(res == expected)
    }

    test("minimal") {
      val res = fromSettings(
        "<settings><proxies><proxy><host>proxy</host></proxy></proxies></settings>"
      )
      val expected = Map(
        "http.proxyProtocol"  -> "https",
        "https.proxyProtocol" -> "https",
        "http.proxyHost"      -> "proxy",
        "https.proxyHost"     -> "proxy"
      )
      assert(res == expected)
    }

    test("encodings") {
      def password(declaration: String, charset: Charset): Option[String] =
        fromSettings(
          declaration + "<settings><proxies><proxy><host>proxy</host>" +
            "<password>p\u00e9</password></proxy></proxies></settings>",
          charset
        ).get("http.proxyPassword")
      val latin1 = "<?xml version=\"1.0\" encoding='ISO-8859-1'?>"
      assert(password("", StandardCharsets.UTF_8) == Some("p\u00e9"))
      assert(password("\ufeff", StandardCharsets.UTF_8) == Some("p\u00e9"))
      assert(password(latin1, StandardCharsets.ISO_8859_1) == Some("p\u00e9"))
      assert(password("\ufeff", StandardCharsets.UTF_16LE) == Some("p\u00e9"))
      assert(password("\ufeff", StandardCharsets.UTF_16BE) == Some("p\u00e9"))
    }

    test("no proxy") {
      assert(fromSettings("<settings></settings>").isEmpty)
      assert(fromSettings("<settings><proxies/></settings>").isEmpty)
    }

    test("malformed address") {
      assertThrows[IllegalArgumentException] {
        SetupProxy.setProxyProperties("localhost:3128", null, null, null)
      }
    }
  }
}
