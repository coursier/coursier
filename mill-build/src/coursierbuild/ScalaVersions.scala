package coursierbuild

object ScalaVersions {
  def scala3   = "3.3.9"
  def scala213 = "2.13.18"
  def scala212 = "2.12.21"

  def scala3Latest = "3.10.1"

  // Only for the cli module itself: as an application rather than a library, it doesn't
  // force its Scala 3 version onto anyone, and can use the latest one. Its module
  // dependencies stay on `scala3`, whose TASTy files later Scala 3 versions can read.
  def scala3Cli = scala3Latest
  // For the Scala 3 test modules (see LatestScala3Module), as some test dependencies
  // (dotty-cps-async) require a Scala 3 version newer than `scala3`. Kept in sync with
  // `scala3Cli`, as `cli.test` depends on Scala 3 test modules.
  def scala3Tests = scala3Latest

  // scala-steward:off
  // (Scala Steward would bump it to the latest Scala 3 version, like `scala3Latest`)
  // For all the Scala Native modules, the CLI one included. They're only published as snapshots
  // for now, so they needn't stick to the 3.3 LTS like the other published modules, and use the
  // next LTS.
  def scala3Native = "3.9.0"
  // scala-steward:on

  // TODO SCALA_213_BASELINE search for this TODO in the codebase
  // for cleanup tasks when we move to Scala 2.13 as as the baseline
  //
  // Scala 2.12 is only supported by the modules sbt-coursier depends on (util, core, cache,
  // coursier - see scripts/publish-local-coursier.sh in coursier/sbt-coursier), and by the
  // modules testing them. Everything else is built for Scala 2.13 and 3 only.
  //
  // Only the JVM modules are cross-built at all: the Scala.js ones are built with `scala3` alone,
  // the Scala Native ones with `scala3Native` alone, and they aren't cross-built (see
  // CsScalaJsModule and CsScalaNativeModule).
  val all            = Seq(scala213, scala212, scala3)
  val allButScala212 = Seq(scala213, scala3)

  def scalaJs = "1.23.0"

  def scalaNative = "0.5.14"
}
