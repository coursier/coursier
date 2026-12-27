package coursierbuild.modules

import coursierbuild.{Deps, ScalaVersions}
import mill.*
import mill.scalalib.*
import mill.scalanativelib.ScalaNativeModule

/** Compiles the Scala 3 flavour of a module with [[ScalaVersions.scala3Tests]] rather than
  * [[ScalaVersions.scala3]], while its module dependencies stay on the latter.
  *
  * Only meant for test modules, and the test helpers they depend on: they're not published, so they
  * don't force their Scala 3 version onto anyone. Anything depending on such a module must mix this
  * in too, as earlier Scala 3 versions can't read the TASTy files of later ones.
  *
  * The Scala Native modules keep their version, [[ScalaVersions.scala3Native]]: it's recent enough
  * for those test dependencies. And a test module gets the resolution parameters of its outer
  * module, that force the Scala artifacts to the version of the latter - `scala-library` among
  * them, from Scala 3.8 on - so that a Scala Native test module can't be on a later version than
  * its outer module.
  */
trait LatestScala3Module extends ScalaModule {
  override abstract def scalaVersion: T[String] = Task {
    val sv = super.scalaVersion()
    this match {
      case _: ScalaNativeModule     => sv
      case _ if sv.startsWith("3.") => ScalaVersions.scala3Tests
      case _                        => sv
    }
  }
  def scalacOptions = Task {
    val opts = super.scalacOptions()
    if (scalaVersion().startsWith("3."))
      // -Yfuture-lazy-vals (see CsScalaModule) is the default from Scala 3.8 on, and later
      // versions warn about it. CsScalaModule only passes it to earlier versions, but test
      // modules get the options of their outer module, that can be on such a version. The
      // sources are written for ScalaVersions.scala3 (and are often shared with Scala 2), so
      // stick to its language version, rather than getting migration warnings about `using` for
      // implicit arguments, `x: _*`, etc.
      opts.filter(_ != "-Yfuture-lazy-vals") ++ Seq("-source", "3.3")
    else opts
  }
  // published for the JVM and Scala.js only: the Scala Native modules use the JVM one, their own
  // standard library being scala3lib_native0.5_3, that Mill adds
  private def scala3Library(sv: String): Dep =
    this match {
      case _: ScalaNativeModule => mvn"org.scala-lang:scala3-library_3:$sv"
      case _                    => Deps.scala3Library(sv)
    }
  def mvnDeps = Task {
    val sv = scalaVersion()
    // From Scala 3.8 on, scala3-library is empty, and the standard library is all in
    // scala-library. The module dependencies pull an earlier scala3-library, that has its own
    // copy of many scala-library classes. This evicts it (see `Cli#mvnDeps` too).
    val scala3Lib = if (sv.startsWith("3.")) Seq(scala3Library(sv)) else Nil
    super.mvnDeps() ++ scala3Lib
  }
}
