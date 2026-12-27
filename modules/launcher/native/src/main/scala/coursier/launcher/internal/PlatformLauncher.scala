package coursier.launcher.internal

import java.io.{FilterOutputStream, InputStream, OutputStream}
import java.util.jar.{JarOutputStream, Manifest}
import java.util.zip.{ZipEntry, ZipException, ZipOutputStream}

import scala.scalanative.meta.LinktimeInfo

import coursier.cache.digest.MessageDigest

private[launcher] object PlatformLauncher {

  /** Resource embedded in the binary, null if it can't be found
    *
    * Applications need to enable `nativeEmbedResources` (Mill) or `withEmbedResources` for that to
    * work.
    */
  def resource(cls: Class[_], path: String): InputStream = {
    // Scala Native doesn't embed .jar files, the build gives them another extension
    val path0 = if (path.endsWith(".jar")) path + ".bin" else path
    cls.getResourceAsStream("/" + path0)
  }

  def sha256Digest(): MessageDigest =
    coursier.cache.digest.messageDigest("SHA-256")

  /** Encodes `content` with the system OEM code page of Windows, if there's one
    *
    * Scala Native only supports a few charsets, that none of these code pages use, so this asks
    * Windows to encode things.
    */
  def oemEncode(content: String): Option[Array[Byte]] =
    if (LinktimeInfo.isWindows) WindowsCodePage.oemEncode(content)
    else None

  /** Whether `ex` was thrown by a `ZipOutputStream` upon entries with the same name */
  def isDuplicateEntry(ex: ZipException): Boolean =
    ex.getMessage.startsWith("Entry already exists")

  // The ZipOutputStream of Scala Native doesn't support ZIP64, and writes corrupted files beyond these
  private def maxEntryCount = 0xffff
  private def maxSize       = 0xffffffffL

  private def checkEntryCount(count: Int, maxEntryCount: Int): Unit =
    if (count > maxEntryCount)
      throw new UnsupportedOperationException(
        s"Generating JARs with more than $maxEntryCount entries is not supported by this launcher"
      )

  private final class LimitedOutputStream(os: OutputStream, maxSize: Long)
      extends FilterOutputStream(os) {
    private var size = 0L
    private def add(len: Int): Unit = {
      size += len
      if (size > maxSize)
        throw new UnsupportedOperationException(
          s"Generating JARs larger than $maxSize bytes is not supported by this launcher"
        )
    }
    override def write(b: Int): Unit = {
      add(1)
      os.write(b)
    }
    override def write(b: Array[Byte], off: Int, len: Int): Unit = {
      add(len)
      os.write(b, off, len)
    }
  }

  /** Throws upon too many entries or too much content, rather than writing a corrupted file */
  def zipOutputStream(os: OutputStream): ZipOutputStream =
    zipOutputStream(os, maxEntryCount, maxSize)
  def zipOutputStream(os: OutputStream, maxEntryCount: Int, maxSize: Long): ZipOutputStream =
    new ZipOutputStream(new LimitedOutputStream(os, maxSize)) {
      private var count = 0
      override def putNextEntry(entry: ZipEntry): Unit = {
        checkEntryCount(count + 1, maxEntryCount)
        super.putNextEntry(entry)
        count += 1
      }
    }

  /** Throws upon too many entries or too much content, rather than writing a corrupted file */
  def jarOutputStream(os: OutputStream, manifest: Manifest): JarOutputStream =
    jarOutputStream(os, manifest, maxEntryCount, maxSize)
  def jarOutputStream(
    os: OutputStream,
    manifest: Manifest,
    maxEntryCount: Int,
    maxSize: Long
  ): JarOutputStream =
    new JarOutputStream(new LimitedOutputStream(os, maxSize), manifest) {
      // The manifest, that the constructor of JarOutputStream writes. This is only set after that.
      private var count = 1
      override def putNextEntry(entry: ZipEntry): Unit = {
        checkEntryCount(count + 1, maxEntryCount)
        super.putNextEntry(entry)
        count += 1
      }
    }
}
