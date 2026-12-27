package coursier.cache.internal

import java.nio.charset.StandardCharsets

import scala.scalanative.runtime.Intrinsics.castRawPtrToLong
import scala.scalanative.runtime.toRawPtr
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** On macOS, libarchive decomposes the characters of the names that archives have in UTF-8, "é"
  * becoming "e" and an accent, which can't be disabled
  */
private[internal] object MacNames {

  /** Composes characters back, like libarchive does on other platforms */
  def composed(name: String): String =
    if (name.forall(_ < 0x80)) name
    else {
      // the encoding of file names on macOS, only its iconv knows about it
      val cd = iconv.iconv_open(c"UTF-8", c"UTF-8-MAC")
      if (castRawPtrToLong(toRawPtr(cd)) == -1L) name
      else
        try {
          val input      = name.getBytes(StandardCharsets.UTF_8)
          val output     = new Array[Byte](input.length * 2)
          val inputPtr   = stackalloc[Ptr[Byte]]()
          val inputLeft  = stackalloc[CSize]()
          val outputPtr  = stackalloc[Ptr[Byte]]()
          val outputLeft = stackalloc[CSize]()
          !inputPtr = input.at(0)
          !inputLeft = input.length.toCSize
          !outputPtr = output.at(0)
          !outputLeft = output.length.toCSize
          val converted =
            iconv.iconv(cd, inputPtr, inputLeft, outputPtr, outputLeft).toLong != -1L &&
            // writes what it can be keeping, waiting for more accents
            iconv.iconv(cd, null, null, outputPtr, outputLeft).toLong != -1L
          if (converted)
            new String(output, 0, output.length - (!outputLeft).toInt, StandardCharsets.UTF_8)
          else name
        }
        finally {
          iconv.iconv_close(cd)
          ()
        }
    }

  @extern
  @link("iconv")
  private object iconv {
    def iconv_open(to: CString, from: CString): Ptr[Byte] = extern
    def iconv(
      cd: Ptr[Byte],
      input: Ptr[Ptr[Byte]],
      inputLeft: Ptr[CSize],
      output: Ptr[Ptr[Byte]],
      outputLeft: Ptr[CSize]
    ): CSize = extern
    def iconv_close(cd: Ptr[Byte]): CInt = extern
  }
}
