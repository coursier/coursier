package coursier.core

import utest._

object ParseTests extends TestSuite {

  private def regexWithFallbackConfig(config: Configuration)
    : Option[(Configuration, Configuration)] =
    Parse.fallbackConfigRegex.findAllMatchIn(config.value).toSeq match {
      case Seq(m) =>
        val main     = Configuration(config.value.substring(m.start(1), m.end(1)))
        val fallback = Configuration(config.value.substring(m.start(2), m.end(2)))
        Some((main, fallback))
      case _ =>
        None
    }

  val tests = Tests {
    test("withFallbackConfig") {
      val inputs = Seq(
        "",
        "(",
        ")",
        "()",
        "compile",
        "runtime",
        "default",
        "default(compile)",
        "default(runtime)",
        "master(compile)",
        "runtime(default)",
        "(runtime)",
        "default()",
        "a((b))",
        "a(b)(c)",
        "a)b(c)",
        "a(b))",
        "(a(b))",
        "foo(bar",
        "foo)bar"
      )

      for (s <- inputs) {
        val cfg      = Configuration(s)
        val expected = regexWithFallbackConfig(cfg)
        val actual   = Parse.withFallbackConfig(cfg)
        assert(actual == expected)
      }
    }
  }
}
