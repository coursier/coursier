package coursier.cache

import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe._

/** Scala Native counterpart of the JVM `PlatformTestUtil`.
  *
  * The helpers it holds on the JVM are all http4s-, TLS- or classpath-resource-based, none of which
  * exists here - Native tests use [[RawHttpServer]] instead.
  */
abstract class PlatformTestUtil {

  /** The host [[RawHttpServer]] listens on
    *
    * Not `localhost`: WinHTTP tries `::1` first, and on Windows, a connection refused there only
    * fails after about 2 seconds (the SYN is retransmitted), before falling back to `127.0.0.1`.
    */
  def loopbackHost: String = "127.0.0.1"

  /** Whether this runs under Wine, whose Windows emulation differs from a real Windows
    *
    * Wine's ntdll exports `wine_get_version`, Windows' doesn't.
    */
  lazy val underWine: Boolean =
    if (LinktimeInfo.isWindows) {
      val ntdll = PlatformTestUtil.kernel32.GetModuleHandleA(c"ntdll.dll")
      ntdll != null &&
      PlatformTestUtil.kernel32.GetProcAddress(ntdll, c"wine_get_version") != null
    }
    else false

  /** See `TestUtil.fileUrl`
    *
    * On Windows, Scala Native's `Path#toUri` puts the Windows path as is in the URI, which then
    * fails to parse (`Relative path in C:\...`). This builds the URI the JVM does.
    */
  protected def platformFileUrl(path: os.Path): String =
    if (LinktimeInfo.isWindows) {
      val slashed = path.toString.replace('\\', '/')
      val uri     = new java.net.URI("file", null, "/" + slashed, null)
      // the JVM gives file:///C:/..., with an empty authority
      "file://" + uri.toASCIIString.stripPrefix("file:")
    }
    else
      path.toNIO.toUri.toString
}

object PlatformTestUtil {
  @extern
  @link("kernel32")
  object kernel32 {
    def GetModuleHandleA(name: CString): Ptr[Byte]                  = extern
    def GetProcAddress(module: Ptr[Byte], name: CString): Ptr[Byte] = extern
  }
}
