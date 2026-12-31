package coursier.launcher.internal

import java.io.{InputStream, OutputStream}
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.jar.{JarOutputStream, Manifest}
import java.util.zip.{ZipException, ZipOutputStream}

import scala.util.control.NonFatal

private[launcher] object PlatformLauncher {

  /** Resource of the launcher module, null if it can't be found */
  def resource(cls: Class[_], path: String): InputStream =
    cls.getClassLoader.getResourceAsStream(path)

  def sha256Digest(): MessageDigest =
    MessageDigest.getInstance("SHA-256")

  /** Encodes `content` with the system OEM code page of Windows, if there's one and it's supported
    */
  def oemEncode(content: String): Option[Array[Byte]] =
    oemCharset().map(content.getBytes(_))

  private def oemCharset(): Option[Charset] =
    if (coursier.paths.Util.useJni())
      try Option(coursier.jniutils.WindowsCodePages.oemCharset())
      catch {
        case NonFatal(_) => None
      }
    else
      None

  /** Whether `ex` was thrown by a `ZipOutputStream` upon entries with the same name */
  def isDuplicateEntry(ex: ZipException): Boolean =
    ex.getMessage.startsWith("duplicate entry")

  def zipOutputStream(os: OutputStream): ZipOutputStream =
    new ZipOutputStream(os)
  def jarOutputStream(os: OutputStream, manifest: Manifest): JarOutputStream =
    new JarOutputStream(os, manifest)
}
