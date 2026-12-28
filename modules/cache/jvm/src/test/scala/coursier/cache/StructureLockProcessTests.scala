package coursier.cache

import coursier.cache.TestUtil._
import utest._

import java.io.File
import java.util.concurrent.TimeUnit

import scala.util.Properties

object StructureLockProcessTests extends TestSuite {

  private def javaPath: String = {
    val ext = if (Properties.isWin) ".exe" else ""
    Seq(sys.props("java.home"), "bin", "java" + ext).mkString(File.separator)
  }

  val tests = Tests {

    // threads of a single process exclude each other without the lock file, hence the processes
    test("only one process at a time has the structure lock") {
      // On Windows, opening a file being deleted fails, and that's only retried a few times
      if (Properties.isWin) "disabled"
      else
        withTmpDir { dir =>
          val cache = dir / "cache"
          val processes = (0 until 4).map { _ =>
            new ProcessBuilder(
              javaPath,
              "-cp",
              sys.props("java.class.path"),
              "coursier.cache.StructureLockProcess",
              cache.toString,
              (dir / "marker").toString,
              "200"
            ).inheritIO().start()
          }
          try {
            val exitCodes = processes.map { p =>
              if (p.waitFor(1L, TimeUnit.MINUTES)) p.exitValue()
              else sys.error("Timeout")
            }
            assert(exitCodes.forall(_ == 0))
          }
          finally processes.foreach(_.destroyForcibly())
          val leftOver = os.list(cache)
          assert(leftOver.isEmpty)
          ""
        }
    }
  }
}
