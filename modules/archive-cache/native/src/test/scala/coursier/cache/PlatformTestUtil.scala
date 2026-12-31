package coursier.cache

object PlatformTestUtil {

  /** Errors upon zip archives with a symbolic link whose target is too long
    *
    * libarchive only decompresses the start of such targets, and has its own limit on their
    * compressed size.
    */
  def hugeLinkErrors: Seq[String] =
    Seq(
      "has a target longer than 4096 bytes",
      "oversized link entry",
      "Read error skipping symlink target name"
    )

  /** Some tests write to processes that exited already */
  def handleSigpipe(): Unit =
    coursier.exec.Sigpipe.handle()
}
