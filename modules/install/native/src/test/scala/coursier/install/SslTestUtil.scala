package coursier.install

object SslTestUtil {

  /** What failed TLS handshakes throw */
  def handshakeException(message: String): Exception =
    new coursier.cache.net.SSLHandshakeException(message)
}
