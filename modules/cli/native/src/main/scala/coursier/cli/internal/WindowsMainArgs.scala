package coursier.cli.internal

import java.nio.charset.StandardCharsets

import scala.collection.mutable
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Reads arguments back from the command line Windows kept for the process
  *
  * Scala Native gets them encoded in the ANSI code page, and decodes them as UTF-8, which breaks
  * anything but ASCII. This is the counterpart of `WindowsMainArgs` of the JVM CLI, that does that
  * for GraalVM native images.
  */
object WindowsMainArgs {

  @extern
  private object kernel32 {
    def GetCommandLineW(): Ptr[CChar16]         = extern
    def LocalFree(memory: Ptr[Byte]): Ptr[Byte] = extern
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

  @link("shell32")
  @extern
  private object shell32 {
    def CommandLineToArgvW(commandLine: Ptr[CChar16], argc: Ptr[CInt]): Ptr[Ptr[CChar16]] = extern
  }

  def get(args: Array[String]): Array[String] =
    if (LinktimeInfo.isWindows)
      if (args.isEmpty) args
      else merge(args, fromCommandLine(), altered)
    else args

  /** Picks arguments among those `main` got and those of the command line, executable excluded
    *
    * The C runtime expands wildcards, so that arguments of the command line can correspond to one
    * or several ones of `main`, that are left alone.
    *
    * @param altered
    *   what `main` gets for an argument of the command line
    */
  private[internal] def merge(
    args: Array[String],
    fromCommandLine: Seq[String],
    altered: String => String
  ): Array[String] =
    if (fromCommandLine.length == args.length)
      args.zip(fromCommandLine).map {
        case (arg, other) =>
          def expanded = isWildcard(other) && altered(other) != arg
          // ASCII arguments aren't altered by the encoding issue, so ones that differ were expanded
          if (isAscii(other) || expanded) arg else other
      }
    else {
      // Only wildcards are expanded: positions match before the first one, and after the last one
      val before = fromCommandLine.takeWhile(!isWildcard(_))
      val after =
        fromCommandLine.drop(before.length).reverse.takeWhile(!isWildcard(_)).reverse
      val beforeCount = math.min(before.length, args.length)
      val afterCount  = math.min(after.length, args.length - beforeCount)
      def restore(args: Array[String], others: Seq[String]): Array[String] =
        args.zip(others).map {
          case (arg, other) => if (altered(other) == arg) other else arg
        }
      restore(args.take(beforeCount), before) ++
        restoreByValue(
          args.slice(beforeCount, args.length - afterCount),
          fromCommandLine.slice(before.length, fromCommandLine.length - after.length),
          altered
        ) ++
        restore(args.takeRight(afterCount), after.takeRight(afterCount))
    }

  /** Picks arguments among `fromCommandLine` when their positions in `args` aren't known
    *
    * Several ones can be altered the same way. These are in the same order on both sides, unless
    * there are file names among them: we can't tell which ones these are, so all are left alone.
    */
  private def restoreByValue(
    args: Array[String],
    fromCommandLine: Seq[String],
    altered: String => String
  ): Array[String] = {
    val candidates = fromCommandLine.filter(!isAscii(_)).groupBy(altered)
    val counts     = args.groupBy(identity).map { case (arg, l) => (arg, l.length) }
    val remaining = mutable.Map.empty[String, Iterator[String]] ++ candidates.collect {
      case (arg, others) if counts.get(arg).contains(others.length) => (arg, others.iterator)
    }
    args.map(arg => remaining.get(arg).fold(arg)(_.next()))
  }

  private def isAscii(s: String): Boolean =
    s.forall(_ <= 0x7f)

  private def isWildcard(s: String): Boolean =
    s.exists(c => c == '*' || c == '?')

  /** Encodes `s` in the ANSI code page, and decodes it as UTF-8 */
  private def altered(s: String): String = {
    val chars = s.toCharArray
    val input = chars.at(0).asInstanceOf[Ptr[CChar16]]
    def convert(output: Ptr[Byte], outputLength: Int): Int =
      kernel32.WideCharToMultiByte(
        0.toUInt, // CP_ACP
        0.toUInt,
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
      convert(output.at(0), length)
      new String(output, StandardCharsets.UTF_8)
    }
    else s
  }

  private def fromCommandLine(): Seq[String] = {
    val argc = stackalloc[CInt]()
    !argc = 0
    val argv = shell32.CommandLineToArgvW(kernel32.GetCommandLineW(), argc)
    if (argv == null) Nil
    else
      try (1 until !argc).map(i => fromWide(argv(i)))
      finally {
        kernel32.LocalFree(argv.asInstanceOf[Ptr[Byte]])
        ()
      }
  }

  private def fromWide(s: Ptr[CChar16]): String = {
    val b = new StringBuilder
    var i = 0
    while (s(i).toInt != 0) {
      b += s(i).toInt.toChar
      i += 1
    }
    b.result()
  }
}
