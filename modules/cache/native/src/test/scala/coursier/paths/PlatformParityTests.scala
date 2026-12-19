package coursier.paths

import java.nio.file.Paths

import scala.scalanative.meta.LinktimeInfo

import coursier.util.WebPage
import utest._

object PlatformParityTests extends TestSuite {

  /** Runs `f`, unless on Windows, where the Unix paths these tests compare are parsed differently
    */
  private def onUnix(f: => Unit): Unit =
    if (LinktimeInfo.isWindows) ()
    else f

  val tests = Tests {

    test("CoursierPaths") {
      val home = Paths.get("/Users/alice")

      test("xdgPath ignores relative paths per XDG spec") {
        onUnix {
          assert(CoursierPaths.xdgPath("/var/cache", ".cache", home) == Paths.get("/var/cache"))
          assert(
            CoursierPaths.xdgPath("relative/cache", ".cache", home) ==
              Paths.get("/Users/alice/.cache")
          )
          assert(CoursierPaths.xdgPath("", ".cache", home) == Paths.get("/Users/alice/.cache"))
          assert(CoursierPaths.xdgPath(null, ".cache", home) == Paths.get("/Users/alice/.cache"))
        }
      }

      test("defaultConfigDirectories includes Preferences on macOS") {
        onUnix {
          val macDirs = CoursierPaths.defaultConfigDirectories(
            mac = true,
            homeDir = home,
            xdgConfigHome = null
          )
          assert(
            macDirs.toSeq == Seq(
              Paths.get("/Users/alice/Library/Application Support/Coursier"),
              Paths.get("/Users/alice/Library/Preferences/Coursier")
            )
          )
        }
      }

      test("defaultConfigDirectories uses XDG on Linux") {
        onUnix {
          val linuxDefault = CoursierPaths.defaultConfigDirectories(
            mac = false,
            homeDir = home,
            xdgConfigHome = null
          )
          assert(linuxDefault.toSeq == Seq(Paths.get("/Users/alice/.config/coursier")))

          val linuxXdg = CoursierPaths.defaultConfigDirectories(
            mac = false,
            homeDir = home,
            xdgConfigHome = "/etc/xdg-custom"
          )
          assert(linuxXdg.toSeq == Seq(Paths.get("/etc/xdg-custom/coursier")))
        }
      }

      test("Windows directories") {
        if (LinktimeInfo.isWindows)
          if (
            System.getenv("COURSIER_CACHE") == null && System.getProperty("coursier.cache") == null
          ) {
            val cache = CoursierPaths.cacheDirectoryPath().toString
            for (local <- Option(System.getenv("LOCALAPPDATA")))
              assert(cache.startsWith(local))
            assert(cache.endsWith("Coursier\\cache\\v1"))
          }
      }
    }

    test("WebPageCompatibility") {
      test("ignores data-href and non-anchor elements") {
        val html =
          """<html><body>
            |<aside href="ignored.jar"></aside>
            |<a data-href="wrong.jar">no real href</a>
            |<a data-href="wrong2.jar" href="right.jar">entry</a>
            |<a class="x" href='single.jar'>single</a>
            |<a href=unquoted.jar>unquoted</a>
            |<a href="a&amp;b.jar">escaped</a>
            |</body></html>""".stripMargin
        val links = WebPage.listWebPageRawElements(html).toVector
        assert(links == Vector("right.jar", "single.jar", "unquoted.jar", "a&b.jar"))
      }
    }

  }
}
