package coursierbuild.modules

import mill._, mill.scalanativelib._

/** Mixed in the Scala Native test modules, after Mill's `ScalaNativeTests`.
  *
  * Used as a marker to select the Scala Native test modules with `__:CsScalaNativeTests`.
  *
  * When `COURSIER_NATIVE_TEST_RUNNER` is set, the test binary is run through it, like
  * `$COURSIER_NATIVE_TEST_RUNNER <binary> <args...>`. Along with `COURSIER_MINGW_TOOLCHAIN` (see
  * [[CsScalaNativeToolchain]]), this runs the Windows tests on Linux under Wine.
  */
trait CsScalaNativeTests extends TestScalaNativeModule with CsScalaNativeToolchain {

  def nativeTestRunner: T[Option[String]] = Task.Input {
    Task.env.get("COURSIER_NATIVE_TEST_RUNNER").filter(_.nonEmpty)
  }

  def nativeLink = Task {
    val binary = super.nativeLink()
    nativeTestRunner() match {
      case None => binary
      case Some(runner) =>
        val script = Task.dest / "run-test-binary"
        os.write.over(
          script,
          s"""#!/bin/sh
             |exec '$runner' '${binary.path}' "$$@"
             |""".stripMargin,
          perms = "rwxr-xr-x"
        )
        PathRef(script)
    }
  }
}
