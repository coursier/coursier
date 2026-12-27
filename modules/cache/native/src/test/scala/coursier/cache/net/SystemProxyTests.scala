package coursier.cache.net

import java.net.{InetAddress, ServerSocket}
import java.nio.charset.StandardCharsets

import coursier.cache.CacheUrl
import utest._

object SystemProxyTests extends TestSuite {

  private def find(url: String, props: (String, String)*): Option[SystemProxy] =
    SystemProxy.find(new URL(url), props.toMap.get(_))

  private def proxy(url: String, props: (String, String)*): Option[Proxy] =
    find(url, props: _*).map(_.proxy)

  private val address = Seq("http.proxyHost" -> "proxy", "http.proxyPort" -> "3128")
  private val creds   = Seq("http.proxyUser" -> "user", "http.proxyPassword" -> "pass")

  // SystemProxyTests changes system properties, restore them after each test
  private def withProperties[T](values: (String, String)*)(f: => T): T = {
    val saved = values.map { case (k, _) => k -> Option(System.getProperty(k)) }
    try {
      for ((k, v) <- values) System.setProperty(k, v)
      f
    }
    finally
      saved.foreach {
        case (k, Some(v)) => System.setProperty(k, v)
        case (k, None)    => System.clearProperty(k)
      }
  }

  val tests = Tests {
    test("address") {
      assert(proxy("http://a.com/b").isEmpty)
      assert(proxy("http://a.com/b", address: _*) == Some(Proxy("proxy", 3128)))
      assert(proxy("https://a.com/b", address: _*).isEmpty)
      assert(proxy("file:///a/b", address: _*).isEmpty)
      assert(proxy("http://a.com/b", "http.proxyHost" -> "proxy") == Some(Proxy("proxy", 80)))
      assert(proxy("https://a.com/b", "https.proxyHost" -> "proxy") == Some(Proxy("proxy", 443)))
    }

    test("excluded hosts") {
      def excluded(host: String, nonProxyHosts: String*): Boolean =
        proxy(
          s"http://$host/b",
          (address ++ nonProxyHosts.map("http.nonProxyHosts" -> _)): _*
        ).isEmpty

      assert(excluded("localhost"))
      assert(excluded("127.0.0.1"))
      assert(excluded("[::1]:8080"))
      assert(!excluded("a.com"))
      // the default ones still apply
      assert(excluded("localhost", "a.com"))
      assert(!excluded("localhost", ""))
      assert(excluded("A.com", "b.com|a.COM"))
      assert(excluded("repo.corp.com", "*.corp.com"))
      assert(!excluded("corp.com", "*.corp.com"))
      assert(excluded("10.1.2.3", "10.*"))
      assert(!excluded("110.1.2.3", "10.*"))
      assert(excluded("a.corp.com", "*corp*"))
    }

    test("credentials") {
      def authorization(url: String, props: Seq[(String, String)]): Option[String] =
        find(url, props: _*).flatMap(_.authorization)
      val expected = Some("Basic dXNlcjpwYXNz")

      assert(authorization("http://a.com/b", address).isEmpty)
      assert(authorization("http://a.com/b", address ++ creds) == expected)

      // only sent in clear if allowed to
      val https = address ++ creds ++ Seq("http.proxyProtocol" -> "https")
      assert(authorization("http://a.com/b", https).isEmpty)

      // https.proxyProtocol defaults to https, but the http.* credentials are for the same proxy
      val both = address ++ creds ++
        Seq("https.proxyHost" -> "proxy", "https.proxyPort" -> "3128")
      assert(authorization("https://a.com/b", both) == expected)

      // not sent to another proxy
      val other = address ++ creds ++
        Seq("https.proxyHost" -> "other", "https.proxyPort" -> "3128")
      assert(authorization("https://a.com/b", other).isEmpty)
      val otherPort = address ++ creds ++
        Seq("https.proxyHost" -> "proxy", "https.proxyPort" -> "3129")
      assert(authorization("https://a.com/b", otherPort).isEmpty)
    }

    test("request") {
      val server            = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
      @volatile var request = Seq.empty[String]
      // answers 407 until it gets credentials, like actual proxies
      val thread = new Thread("system-proxy-test") {
        setDaemon(true)
        override def run(): Unit =
          try
            while (true) {
              val socket = server.accept()
              try {
                val in = socket.getInputStream
                val b  = new StringBuilder
                var c  = 0
                while (!b.endsWith("\r\n\r\n") && { c = in.read(); c >= 0 })
                  b.append(c.toChar)
                request = b.result().linesIterator.filter(_.nonEmpty).toVector
                val authorized = request.contains("Proxy-Authorization: Basic dXNlcjpwYXNz")
                val response =
                  if (authorized)
                    "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello"
                  else
                    "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                      "Proxy-Authenticate: Basic realm=\"proxy\"\r\n" +
                      "Content-Length: 0\r\nConnection: close\r\n\r\n"
                socket.getOutputStream.write(response.getBytes(StandardCharsets.US_ASCII))
                socket.getOutputStream.flush()
              }
              finally socket.close()
            }
          catch {
            case _: java.net.SocketException => // server closed
          }
      }
      thread.start()
      try
        withProperties(
          "http.proxyHost"     -> "127.0.0.1",
          "http.proxyPort"     -> server.getLocalPort.toString,
          "http.proxyUser"     -> "user",
          "http.proxyPassword" -> "pass"
        ) {
          val conn = CacheUrl.urlConnection("http://repo.invalid/a", None)
          try {
            val is      = conn.getInputStream
            val content = scala.io.Source.fromInputStream(is, "UTF-8").mkString
            assert(content == "hello")
          }
          finally CacheUrl.closeConn(conn)
          // the WinHTTP of Wine adds the default port
          val requestLine = request.headOption.map(_.replace("invalid:80/", "invalid/"))
          assert(requestLine == Some("GET http://repo.invalid/a HTTP/1.1"))
        }
      finally server.close()
    }
  }
}
