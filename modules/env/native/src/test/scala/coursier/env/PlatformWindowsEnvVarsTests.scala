package coursier.env

import utest._

import scala.util.{Properties, Random}

object PlatformWindowsEnvVarsTests extends TestSuite {

  private def withName[T](f: String => T): T = {
    val name = s"COURSIER_TEST_${Random.alphanumeric.take(10).mkString}"
    try f(name)
    finally PlatformWindowsEnvVars.delete(name)
  }

  val tests = Tests {
    test("get, set, and delete") {
      if (Properties.isWin)
        withName { name =>
          def check(value: String): Unit = {
            PlatformWindowsEnvVars.set(name, value)
            val read = PlatformWindowsEnvVars.get(name)
            assert(read == Some(value))
          }
          val initial = PlatformWindowsEnvVars.get(name)
          assert(initial == None)
          check("some value")
          // not expanded
          check("%JAVA_HOME%\\bin;C:\\foo")
          check("é ✓")
          check("")
          check("a" * 10000)
          PlatformWindowsEnvVars.delete(name)
          val deleted = PlatformWindowsEnvVars.get(name)
          assert(deleted == None)
          // does nothing
          PlatformWindowsEnvVars.delete(name)
        }
    }

    test("updater") {
      if (Properties.isWin)
        withName { name =>
          val updater = WindowsEnvVarUpdater()
          val update  = EnvironmentUpdate(Nil, Seq(name -> "C:\\foo"))
          val updated = updater.applyUpdate(update)
          assert(updated)
          val value = PlatformWindowsEnvVars.get(name)
          assert(value == Some("C:\\foo"))
          val updatedAgain = updater.applyUpdate(update)
          assert(!updatedAgain)
          val reverted = updater.tryRevertUpdate(update)
          assert(reverted)
          val afterRevert = PlatformWindowsEnvVars.get(name)
          assert(afterRevert == None)
        }
    }
  }
}
