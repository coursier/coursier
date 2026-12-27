package coursier.cli.setup

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PrintStream}

import utest._

import scala.concurrent.ExecutionContext.Implicits.global

object ConfirmTests extends TestSuite {

  private def answers(input: String, defaults: Boolean*): (Seq[Boolean], String) = {
    val out = new ByteArrayOutputStream
    val confirm =
      Confirm.ConsoleInput(new ByteArrayInputStream(input.getBytes), new PrintStream(out))
    val res =
      defaults.map(confirm.confirm("Sure?", _).unsafeRun(wrapExceptions = true)(using global))
    (res, out.toString)
  }

  val tests = Tests {
    test("several questions with the same input") {
      val (res, _) = answers("y\nN\n\n\n", true, true, true, false)
      assert(res == Seq(true, false, true, false))
    }

    test("ask again") {
      val (res, out) = answers("maybe\nn\n", true)
      assert(res == Seq(false))
      assert(out == "Sure? [Y/n] Please answer Y or N. [Y/n] ")
    }
  }
}
