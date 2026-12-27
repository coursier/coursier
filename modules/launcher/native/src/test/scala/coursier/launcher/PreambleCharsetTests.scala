package coursier.launcher

import java.nio.charset.StandardCharsets

import scala.scalanative.meta.LinktimeInfo

import coursier.launcher.internal.WindowsCodePage
import utest._

/** Scala Native counterpart of the `PreambleTests` of the JVM */
object PreambleCharsetTests extends TestSuite {

  private val value = "h\u00e9llo-w\u00f6rld"
  private val utf8  = value.getBytes(StandardCharsets.UTF_8)

  private def content(windows: Boolean): Array[Byte] =
    Preamble().copy(javaOpts = Seq(s"-Dfoo=$value")).withOsKind(windows).value

  val tests = Tests {
    test("bat") {
      val expected =
        if (LinktimeInfo.isWindows)
          WindowsCodePage.oemCodePage() match {
            case 437 | 850 => Some("h\u0082llo-w\u0094rld".getBytes(StandardCharsets.ISO_8859_1))
            case 65001     => Some(utf8)
            case _         => None
          }
        else Some(utf8)
      expected match {
        case Some(bytes) =>
          assert(content(windows = true).containsSlice(bytes))
          "ok"
        case None => "disabled"
      }
    }
    test("sh") {
      assert(content(windows = false).containsSlice(utf8))
    }
  }
}
