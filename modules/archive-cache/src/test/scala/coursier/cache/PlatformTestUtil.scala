package coursier.cache

object PlatformTestUtil {

  /** Errors upon zip archives with a symbolic link whose target is too long */
  def hugeLinkErrors: Seq[String] =
    Seq("has a target longer than 4096 bytes")

  /** The JVM does what the tests need already */
  def handleSigpipe(): Unit =
    ()
}
