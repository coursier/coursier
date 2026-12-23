package coursierbuild.modules

import com.goyeau.mill.scalafix.ScalafixModule
import coursierbuild.Deps
import mill._, mill.api.BuildCtx, mill.scalalib._

trait CsScalaModule extends ScalaModule with CoursierJavaModule with ScalafixModule {
  def scalacOptions = Task {
    val sv = scalaVersion()
    val scala212Opts =
      if (sv.startsWith("2.12.")) Seq("-Ypartial-unification", "-language:higherKinds")
      else Nil
    val scala213Opts =
      if (sv.startsWith("2.13.")) Seq("-Ymacro-annotations", "-Wunused:nowarn", "-Ytasty-reader")
      else Nil
    val scala2Opts =
      if (sv.startsWith("2.")) Seq("-Xasync")
      else Nil
    // Use the JDK 25+ compatible lazy vals implementation. It requires an explicit output
    // version, which the `--release` option below provides. It's the default from Scala 3.8 on,
    // where the option is gone (scalac warns about it as a bad option).
    val scala3Opts =
      if (sv.startsWith("3.") && CsScalaModule.scala3Minor(sv) < 8) Seq("-Yfuture-lazy-vals")
      else Nil
    super.scalacOptions() ++ scala212Opts ++ scala213Opts ++ scala2Opts ++ scala3Opts ++ Seq(
      "-deprecation",
      "-feature",
      "--release",
      classFileJvmRelease()
    )
  }
  // Scala 3.8.x only supports Java 17+ output targets; bump the release there.
  override def classFileJvmRelease = Task {
    if (scalaVersion().startsWith("3.") && jvmRelease.toInt < 17) "17"
    else jvmRelease
  }
  // for the coursier-versions snapshot, see Deps.versions
  def repositories = super.repositories() ++ Seq("central:maven-snapshots")
  // Scalafix finds .scalafix.conf by itself when no config is passed, but Mill doesn't track
  // that, so that selective execution wouldn't re-run `fix` when it changes
  def scalafixConfigFile = Task.Source(BuildCtx.workspaceRoot / ".scalafix.conf")
  def scalafixConfig = Task {
    Some(scalafixConfigFile().path)
  }
  // rules from modules/scalafix-rules, enabled by name in .scalafix.conf
  // (build_.package_ is the root module of build.mill, which is compiled along with this file)
  def scalafixToolClasspath = Task {
    super.scalafixToolClasspath() ++ build_.package_.`scalafix-rules`.localClasspath()
  }
  def scalacPluginMvnDeps = Task {
    val sv = scalaVersion()
    val scala212Plugins =
      if (sv.startsWith("2.12.")) Seq(Deps.macroParadise)
      else Nil
    super.scalacPluginMvnDeps() ++ scala212Plugins
  }
}

object CsScalaModule {
  private[modules] def scala3Minor(scalaVersion: String): Int =
    scalaVersion.split('.').lift(1).flatMap(_.toIntOption).getOrElse(
      sys.error(s"Malformed Scala version: $scalaVersion")
    )
}
