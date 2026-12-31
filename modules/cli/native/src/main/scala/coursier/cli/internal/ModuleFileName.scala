package coursier.cli.internal

import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** See `src/main/c/coursier_module.c` */
object ModuleFileName {

  @extern
  private object native {
    def coursier_module_file_name(buffer: Ptr[CUnsignedShort], length: CInt): CInt = extern
  }

  // maximum length of the paths Windows accepts
  private def maxLength = 32768

  /** Path of the current executable, only available on Windows */
  def get(): Option[String] =
    Zone.acquire { implicit zone =>
      val buffer = alloc[CUnsignedShort](maxLength)
      val length = native.coursier_module_file_name(buffer, maxLength)
      if (length > 0) Some(new String(Array.tabulate(length)(i => buffer(i).toInt.toChar)))
      else None
    }
}
