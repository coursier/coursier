package coursier.launcher.internal

import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

private[launcher] object WindowsCodePage {

  @extern
  private object kernel32 {
    def GetOEMCP(): CUnsignedInt = extern
    def WideCharToMultiByte(
      codePage: CUnsignedInt,
      flags: CUnsignedInt,
      input: Ptr[CChar16],
      inputLength: CInt,
      output: Ptr[Byte],
      outputLength: CInt,
      defaultChar: CString,
      usedDefaultChar: Ptr[CInt]
    ): CInt = extern
  }

  // Have characters missing from the code page replaced by '?', like the JVM does, rather than by
  // ones looking like them
  private def WC_NO_BEST_FIT_CHARS = 0x400

  def oemCodePage(): Int = kernel32.GetOEMCP().toInt

  /** Encodes `content` with the system OEM code page, returns None if Windows can't do that */
  def oemEncode(content: String): Option[Array[Byte]] =
    if (content.isEmpty) Some(Array.emptyByteArray)
    else
      // some code pages, like the UTF-8 one, don't accept flags
      encode(content, WC_NO_BEST_FIT_CHARS).orElse(encode(content, 0))

  private def encode(content: String, flags: Int): Option[Array[Byte]] = {
    val codePage = kernel32.GetOEMCP()
    val chars    = content.toCharArray
    val input    = chars.at(0).asInstanceOf[Ptr[CChar16]]

    def convert(output: Ptr[Byte], outputLength: Int): Int =
      kernel32.WideCharToMultiByte(
        codePage,
        flags.toUInt,
        input,
        chars.length,
        output,
        outputLength,
        null,
        null
      )

    val length = convert(null, 0)
    if (length > 0) {
      val output = new Array[Byte](length)
      if (convert(output.at(0), length) == length) Some(output) else None
    }
    else None
  }
}
