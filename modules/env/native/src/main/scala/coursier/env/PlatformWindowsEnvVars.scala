package coursier.env

import java.io.IOException

import scala.annotation.tailrec
import scala.scalanative.meta.LinktimeInfo.isWindows
import scala.scalanative.runtime.Intrinsics.castLongToRawPtr
import scala.scalanative.runtime.fromRawPtr
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Reads and writes the environment variables of the current Windows user, from the registry
  *
  * Behaves like the JNI library that the JVM uses, `coursier.jniutils.WindowsEnvironmentVariables`:
  * values referencing other variables are read as is, and applications are told about changes.
  */
private[env] object PlatformWindowsEnvVars {

  // Same property as on the JVM, to go through PowerShell rather than the native calls
  def enabledByDefault: Boolean =
    !System.getProperty("coursier.jni", "").equalsIgnoreCase("false")

  private def unsupported(): Nothing =
    throw new UnsupportedOperationException(
      "User environment variables are only stored in the registry on Windows"
    )

  def get(name: String): Option[String] =
    if (isWindows) WindowsRegistryEnv.get(name) else unsupported()
  def set(name: String, value: String): Unit =
    if (isWindows) WindowsRegistryEnv.set(name, value) else unsupported()
  def delete(name: String): Unit =
    if (isWindows) WindowsRegistryEnv.delete(name) else unsupported()
}

private object WindowsRegistryEnv {
  private def handle(value: Int): Ptr[Byte] =
    fromRawPtr[Byte](castLongToRawPtr(value.toLong))

  // HKEY_CURRENT_USER, a (LONG) 0x80000001 converted to a pointer
  private def currentUser: Ptr[Byte] = handle(0x80000001)
  private def environmentKey         = "Environment"

  private final val success      = 0
  private final val fileNotFound = 2
  private final val moreData     = 234

  private final val stringType           = 1 // REG_SZ
  private final val expandableStringType = 2 // REG_EXPAND_SZ

  // RRF_RT_REG_SZ | RRF_RT_REG_EXPAND_SZ | RRF_NOEXPAND
  private final val getFlags = 0x00000002 | 0x00000004 | 0x10000000

  private def error(action: String, name: String, code: Int): Nothing =
    throw new IOException(s"Error $action user environment variable $name: Windows error $code")

  // neither names nor values can have those, and what follows would be dropped
  private def wide(s: String)(implicit z: Zone): Ptr[CChar16] = {
    if (s.indexOf(0) >= 0)
      throw new IllegalArgumentException("Null character in environment variable name or value")
    // toCWideStringUTF16LE throws upon empty strings
    val res = alloc[CChar16](s.length + 1) // zeroed
    for (idx <- 0 until s.length)
      res(idx) = s.charAt(idx).toUShort
    res
  }

  def get(name: String): Option[String] =
    Zone.acquire { implicit z =>
      val key   = wide(environmentKey)
      val name0 = wide(name)
      // in bytes, including the terminating null character
      val size = stackalloc[CUnsignedInt]()
      def read(buffer: Ptr[Byte]): Int =
        advapi32.RegGetValueW(currentUser, key, name0, getFlags.toUInt, null, buffer, size)

      // the value can be changed by others between the call asking for its size and the next one
      @tailrec
      def loop(buffer: Ptr[Byte]): Option[String] =
        read(buffer) match {
          case `fileNotFound` => None
          case `success` if buffer != null =>
            val chars = buffer.asInstanceOf[Ptr[CChar16]]
            val value = Array.tabulate((!size).toInt / 2)(idx => chars(idx).toInt.toChar)
            Some(new String(value).takeWhile(_ != 0))
          case `success` | `moreData` => loop(alloc[Byte]((!size).toInt + 2))
          case code                   => error("getting", name, code)
        }
      !size = 0.toUInt
      loop(null)
    }

  def set(name: String, value: String): Unit = {
    // Windows only expands references to other variables in values of that type
    val valueType = if (value.contains("%")) expandableStringType else stringType
    val code = Zone.acquire { implicit z =>
      advapi32.RegSetKeyValueW(
        currentUser,
        wide(environmentKey),
        wide(name),
        valueType.toUInt,
        wide(value).asInstanceOf[Ptr[Byte]],
        ((value.length + 1) * 2).toUInt
      )
    }
    if (code != success)
      error("setting", name, code)
    broadcastChange()
  }

  def delete(name: String): Unit =
    Zone.acquire { implicit z =>
      advapi32.RegDeleteKeyValueW(currentUser, wide(environmentKey), wide(name))
    } match {
      case `success`      => broadcastChange()
      case `fileNotFound` =>
      case code           => error("deleting", name, code)
    }

  /** Has Explorer reload the environment, so that new terminals see the change
    *
    * Best effort: the registry was updated at that point.
    */
  private def broadcastChange(): Unit =
    Zone.acquire { implicit z =>
      user32.SendMessageTimeoutW(
        handle(0xffff), // HWND_BROADCAST
        0x001a.toUInt,  // WM_SETTINGCHANGE
        0.toCSize,
        wide(environmentKey).asInstanceOf[Ptr[Byte]],
        0x0002.toUInt, // SMTO_ABORTIFHUNG
        1000.toUInt,
        null
      )
    }
}

@extern
@link("advapi32")
private object advapi32 {
  def RegGetValueW(
    key: Ptr[Byte],
    subKey: Ptr[CChar16],
    name: Ptr[CChar16],
    flags: CUnsignedInt,
    valueType: Ptr[CUnsignedInt],
    data: Ptr[Byte],
    size: Ptr[CUnsignedInt]
  ): CInt = extern
  def RegSetKeyValueW(
    key: Ptr[Byte],
    subKey: Ptr[CChar16],
    name: Ptr[CChar16],
    valueType: CUnsignedInt,
    data: Ptr[Byte],
    size: CUnsignedInt
  ): CInt = extern
  def RegDeleteKeyValueW(
    key: Ptr[Byte],
    subKey: Ptr[CChar16],
    name: Ptr[CChar16]
  ): CInt = extern
}

@extern
@link("user32")
private object user32 {
  @blocking
  def SendMessageTimeoutW(
    window: Ptr[Byte],
    message: CUnsignedInt,
    wParam: CSize,
    lParam: Ptr[Byte],
    flags: CUnsignedInt,
    timeout: CUnsignedInt,
    result: Ptr[CSize]
  ): CSSize = extern
}
