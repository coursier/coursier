package coursier.cli.internal

import java.io.ByteArrayInputStream
import java.nio.charset.Charset

import utest._

object LineReaderTests extends TestSuite {

  private def inputStream(content: String) =
    new ByteArrayInputStream(content.getBytes(Charset.defaultCharset()))

  val tests = Tests {
    test("several lines") {
      val is    = inputStream("first\nsecond\r\n\nlast")
      val lines = Seq.fill(4)(LineReader.readLine(is))
      assert(lines == Seq("first", "second", "", "last"))
    }

    test("end of input") {
      val is = inputStream("only\n")
      LineReader.readLine(is)
      assertThrows[NoSuchElementException] {
        LineReader.readLine(is)
      }
    }
  }
}
