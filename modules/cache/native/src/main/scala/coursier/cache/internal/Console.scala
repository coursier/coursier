package coursier.cache.internal

import scala.scalanative.unsafe._

/** See `src/main/c/coursier_console.c` */
private[coursier] object Console {

  @extern
  private object native {
    def coursier_console_size(width: Ptr[CInt], height: Ptr[CInt]): CInt              = extern
    def coursier_enable_ansi_output(): CInt                                           = extern
    def coursier_format_time(seconds: CLongLong, buffer: CString, length: CInt): CInt = extern
  }

  /** Width and height of the console, if there's one */
  def size(): Option[(Int, Int)] = {
    val width  = stackalloc[CInt]()
    val height = stackalloc[CInt]()
    if (native.coursier_console_size(width, height) != 0) Some((!width, !height))
    else None
  }

  /** Has the Windows console interpret ANSI escape codes
    *
    * @return
    *   whether they are, always true on other platforms
    */
  def enableAnsiOutput(): Boolean =
    native.coursier_enable_ansi_output() != 0

  /** Writes a number of seconds since the Unix epoch as `yyyy-MM-dd HH:mm:ss`, in the local time
    * zone
    */
  def formatTime(seconds: Long): String = {
    val bufferLength = 64
    val buffer       = stackalloc[CChar](bufferLength)
    if (native.coursier_format_time(seconds, buffer, bufferLength) > 0) fromCString(buffer)
    else seconds.toString
  }
}
