package coursier.cache.loggers

import utest._

object FancyProgressBarTests extends TestSuite {
  private val download = RefreshInfo.DownloadInfo(42L, 0L, Some(100L), 0L, false, false)

  val tests = Tests {
    test("capabilities") {
      val env = Map("COLORTERM" -> "truecolor")
      assert(FancyProgressBar.supported(env))
      assert(FancyProgressBar.supported(Map("COLORTERM" -> "24bit")))
      assert(!FancyProgressBar.supported(Map.empty))
      assert(!FancyProgressBar.supported(env.updated("TERM", "dumb")))
      assert(!FancyProgressBar.supported(env.updated("NO_COLOR", "1")))
    }
    test("width") {
      for (width <- 0 to 120) {
        val line  = FancyProgressBar.render(download, false, width)
        val plain = line.replaceAll("\u001b\\[[0-9;]+m", "")
        assert(plain.length <= width, line.contains("\u001b[0m"))
      }
    }
    test("states") {
      val unknown = download.copy(length = None)
      assert(FancyProgressBar.render(unknown, false, 80).contains("◆"))
      assert(FancyProgressBar.render(unknown, true, 80).contains("100"))
      assert(FancyProgressBar.render(download.copy(success = false), true, 80).contains("failed"))
      assert(FancyProgressBar.render(download.copy(watching = true), false, 80).contains("watch"))
    }
  }
}
