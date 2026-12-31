package coursier.cli.internal

import utest._

object WindowsMainArgsTests extends TestSuite {

  // like with Windows-1252, whose non-ASCII characters aren't valid UTF-8
  private def altered(s: String): String =
    s.map(c => if (c <= 0x7f) c else if (c <= 0xff) '\ufffd' else '?')

  private def merge(args: String*)(fromCommandLine: String*): Seq[String] =
    WindowsMainArgs.merge(args.toArray, fromCommandLine, altered).toSeq

  val tests = Tests {
    test("non-ASCII arguments are read from the command line") {
      val res = merge("fetch", "h\ufffdllo", "a?")("fetch", "h\u00e9llo", "a\u4e2d")
      assert(res == Seq("fetch", "h\u00e9llo", "a\u4e2d"))
    }
    test("expanded wildcards are kept") {
      assert(merge("a.txt", "b.txt")("*.txt") == Seq("a.txt", "b.txt"))
      assert(merge("a.txt")("*.txt") == Seq("a.txt"))
      assert(merge("h\u00e9llo.txt")("*.txt") == Seq("h\u00e9llo.txt"))
      assert(merge("h\ufffdllo.txt")("h\u00e9*.txt") == Seq("h\ufffdllo.txt"))
    }
    test("wildcards matching nothing are read from the command line") {
      assert(merge("h\ufffd*.txt")("h\u00e9*.txt") == Seq("h\u00e9*.txt"))
    }
    test("non-ASCII arguments alongside expanded wildcards") {
      val res = merge("\ufffd", "a.txt", "b.txt", "h\ufffdllo", "\ufffd")(
        "\u00e9",
        "*.txt",
        "h\u00e9llo",
        "\u00e8"
      )
      assert(res == Seq("\u00e9", "a.txt", "b.txt", "h\u00e9llo", "\u00e8"))
    }
    test("file names looking like altered arguments") {
      assert(merge("a", "\ufffd", "\ufffd")("*", "\u00e9") == Seq("a", "\ufffd", "\u00e9"))
      assert(merge("\ufffd", "a", "\ufffd")("\u00e9", "*") == Seq("\u00e9", "a", "\ufffd"))
      // can't tell which one is the file
      val ambiguous = merge("a", "\ufffd", "\ufffd", "b")("*", "\u00e9", "b*")
      assert(ambiguous == Seq("a", "\ufffd", "\ufffd", "b"))
      val unambiguous = merge("a", "b", "\ufffd", "b")("*", "\u00e9", "b*")
      assert(unambiguous == Seq("a", "b", "\u00e9", "b"))
    }
  }
}
