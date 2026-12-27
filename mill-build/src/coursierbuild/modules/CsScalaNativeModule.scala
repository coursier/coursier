package coursierbuild.modules

import coursierbuild.ScalaVersions
import mill._, mill.scalalib._, mill.scalanativelib._

/** The Scala Native modules are all built with [[ScalaVersions.scala3Native]] only, and aren't
  * cross-built, like the Scala.js ones (see [[CsScalaJsModule]]).
  */
trait CsScalaNativeModule extends ScalaNativeModule with CsScala3Module
    with CsScalaNativeToolchain {
  override def scalaVersion = ScalaVersions.scala3Native
  def scalaNativeVersion    = ScalaVersions.scalaNative
  def scalacPluginMvnDeps   = Task(super[ScalaNativeModule].scalacPluginMvnDeps())
  // --release only makes sense when targetting the JVM, and Scala Native's javalib
  // isn't a strict subset of any JDK release anyway. -Yfuture-lazy-vals (see CsScalaModule)
  // picks the lazy vals implementation of JVM bytecode, and requires --release.
  //
  // The sources are mostly shared with modules built with ScalaVersions.scala3 and Scala 2, so
  // stick to the language version of the former (see LatestScala3Module too).
  def scalacOptions = Task {
    val opts = super.scalacOptions().filter(_ != "-Yfuture-lazy-vals")
    val idx  = opts.indexOf("--release")
    val opts0 =
      if (idx < 0) opts
      else opts.take(idx) ++ opts.drop(idx + 2)
    opts0 ++ Seq("-source", "3.3")
  }
  def depManagement = Task {
    super.depManagement() ++
      CsScalaNativeModule.depManagement(scalaVersion(), scalaNativeBinaryVersion())
  }
}

object CsScalaNativeModule {

  // From Scala 3.8 on, scalalib_native0.5_3 holds the whole standard library, and replaces
  // scalalib_native0.5_2.13. But Scala 2.13 artifacts used from Scala 3 (portable-scala-reflect,
  // via scala-java-time) still pull the latter, that has its own copy of the same classes, and that
  // nothing evicts, as its module name differs. Exclude it from portable-scala-reflect, the only
  // one of them here (scala3lib_native0.5_3 pulls scalalib_native0.5_3 anyway). The entry has no
  // version, so it adds the exclusion and leaves the version of portable-scala-reflect alone.
  def depManagement(scalaVersion: String, scalaNativeBinaryVersion: String): Seq[Dep] =
    if (scalaVersion.startsWith("3.") && CsScalaModule.scala3Minor(scalaVersion) >= 8) {
      val platformSuffix = s"_native$scalaNativeBinaryVersion"
      Seq(
        mvn"org.portable-scala:portable-scala-reflect${platformSuffix}_2.13"
          .exclude("org.scala-native" -> s"scalalib${platformSuffix}_2.13")
      )
    }
    else Nil
}
