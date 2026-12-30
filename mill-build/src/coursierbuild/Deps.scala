package coursierbuild

import mill.*
import mill.scalalib.*

object Deps {
  def asm              = mvn"org.ow2.asm:asm:9.11.1"
  def caseApp          = mvn"com.github.alexarchambault::case-app::2.2.0"
  def catsCore         = mvn"org.typelevel::cats-core::${Versions.cats}"
  def catsEffect       = mvn"org.typelevel::cats-effect::3.7.1"
  def classPathUtil    = mvn"io.get-coursier::class-path-util:0.1.4"
  def collectionCompat = mvn"org.scala-lang.modules::scala-collection-compat::2.14.0"
  def concurrentReferenceHashMap =
    mvn"io.github.alexarchambault:concurrent-reference-hash-map:1.1.0"
  // A timestamped snapshot, from central:maven-snapshots (see CsScalaModule#repositories)
  def dataClassVersion = "0.3.3-20261229.095534-2"
  def dataClass        = mvn"io.github.alexarchambault::data-class:$dataClassVersion"
  def dataClass3       = mvn"io.github.alexarchambault:data-class_3:$dataClassVersion"
  def dataClassPlugin(sv: String) = {
    // Snapshot build numbers are specific to each module, and the plugin for
    // ScalaVersions.scala3Native has a different one than the other data-class modules
    val version =
      if (sv == ScalaVersions.scala3Native) "0.3.3-20261229.095534-1"
      else dataClassVersion
    mvn"io.github.alexarchambault:::data-class-plugin:$version"
  }
  def dependency   = mvn"io.get-coursier::dependency::0.3.4"
  def directories  = mvn"io.get-coursier.util:directories-jni:0.2.0"
  def diffUtils    = mvn"io.github.java-diff-utils:java-diff-utils:4.18"
  def dockerClient = mvn"com.spotify:docker-client:8.16.0"
  // Backs `shimScalaAsync` below; used directly by the `async-compat` module, for Scala.js
  def dottyCpsAsync     = mvn"io.github.dotty-cps-async::dotty-cps-async::1.4.2"
  def fastParse         = mvn"com.lihaoyi::fastparse::3.1.1"
  def http4sBlazeServer = mvn"org.http4s::http4s-blaze-server:0.23.19"
  def http4sDsl         = mvn"org.http4s::http4s-dsl:${Versions.http4s}"
  def http4sServer      = mvn"org.http4s::http4s-server:${Versions.http4s}"
  def isTerminal        = mvn"io.github.alexarchambault:is-terminal:0.1.2"
  def java8Compat       = mvn"org.scala-lang.modules::scala-java8-compat:1.0.2"
  def jarjarAbrams      = mvn"com.eed3si9n.jarjarabrams::jarjar-abrams-core:1.18.1"
  def jimfs             = mvn"com.google.jimfs:jimfs:1.3.2"
  def jna               = mvn"net.java.dev.jna:jna:5.19.1"
  def jniUtils          = mvn"io.get-coursier.jniutils:windows-jni-utils:${Versions.jniUtils}"
  def jol               = mvn"org.openjdk.jol:jol-core:0.17"
  def jsch              = mvn"com.github.mwiede:jsch:2.28.10"
  // The Scala 2 and Scala 3 modules use different jsoniter-scala versions, see Versions.scala
  private def jsoniterScalaVersion(sv: String) =
    if (sv.startsWith("3.")) Versions.jsoniterScala else Versions.jsoniterScalaScala2
  def jsoniterCore(sv: String) =
    mvn"com.github.plokhotnyuk.jsoniter-scala::jsoniter-scala-core::${jsoniterScalaVersion(sv)}"
  def jsoniterMacros(sv: String) =
    mvn"com.github.plokhotnyuk.jsoniter-scala::jsoniter-scala-macros:${jsoniterScalaVersion(sv)}"
  def jsoup          = mvn"org.jsoup:jsoup:1.24.1"
  def logbackClassic = mvn"ch.qos.logback:logback-classic:1.6.10"
  def macroParadise  = mvn"org.scalamacros:::paradise:2.1.1"
  def mdoc           = mvn"org.scalameta::mdoc:2.10.0"
  def nativeTerminal =
    mvn"io.github.alexarchambault.native-terminal:native-terminal:${Versions.nativeTerminal}"
  def noCrcZis       = mvn"io.github.alexarchambault.scala-cli.tmp:zip-input-stream:0.1.1"
  def osLib          = mvn"com.lihaoyi::os-lib::0.11.10"
  def plexusArchiver = mvn"org.codehaus.plexus:plexus-archiver:4.16.1"
  // plexus-archiver needs its loggers
  def plexusContainerDefault = mvn"org.codehaus.plexus:plexus-container-default:2.1.1"
    .exclude("junit" -> "junit")
  def plexusUtils      = mvn"org.codehaus.plexus:plexus-utils:4.3.0"
  def pprint           = mvn"com.lihaoyi::pprint::0.9.6"
  def proguard         = mvn"com.guardsquare:proguard-base:7.10.0"
  def pythonNativeLibs = mvn"ai.kien::python-native-libs:0.2.5"
  def scalaAsync       = mvn"org.scala-lang.modules::scala-async::1.0.1"
  // Only used from cache.native, built with Scala 3.3.x: scala-java-locales 1.6.0 and later, and
  // scala-java-time 2.8.0 and later, are built with Scala 3.9.0, whose TASTy files 3.3.x can't read
  def scalaJavaLocales = mvn"io.github.cquiroz::scala-java-locales::1.6.0"
  def scalaJavaTime    = mvn"io.github.cquiroz::scala-java-time::2.11.0"
  def scalaCliConfig(sv: String) =
    if (sv.startsWith("2.12"))
      mvn"org.virtuslab.scala-cli::config:1.1.3"
    else
      scalaCliConfig3(sv)
        .exclude(("com.github.plokhotnyuk.jsoniter-scala", "jsoniter-scala-core_3"))
  // scala-steward:off
  // (the whole block, comments included: Scala Steward rewrites versions in comments too, and
  // #4031 bumped the "config_3 1.18.0" below while leaving the actual dependencies alone)
  // The Scala 2.13 modules still support Java 8, and config_3 1.18.0 and later target Java 17,
  // so they stay at the last release with Java 8 class files (the interface module shades it).
  // The Scala 3 modules use the same artifact, so a pin in .scala-steward.conf would block them
  // too. They stay at 1.18.0 too: 1.19.0 and later are built with Scala 3.9 and depend on
  // scala-library 3.9.0, which is unusable from the Scala 3.3 LTS modules (the 3.3 compiler
  // can't read that stdlib, and it would leak into the dependencies of the published modules).
  private def scalaCliConfig3(sv: String) =
    if (sv.startsWith("2.13")) mvn"org.virtuslab.scala-cli:config_3:1.17.1"
    else mvn"org.virtuslab.scala-cli:config_3:1.18.0"
  // scala-steward:on
  // a platform dependency, so that Scala.js modules get the Scala.js one
  def scala3Library(sv: String) = mvn"org.scala-lang::scala3-library::$sv"
  def scalaCompiler(sv: String) =
    if (sv.startsWith("3.")) mvn"org.scala-lang::scala3-compiler:$sv"
    else mvn"org.scala-lang:scala-compiler:$sv"
  // the Scalafix version that runs, that of scalafix-interfaces in the build.mill header
  // (checked by ScalafixVersion.check)
  def scalafixCore             = mvn"ch.epfl.scala::scalafix-core:0.14.10"
  def scalaJsDom               = mvn"org.scala-js::scalajs-dom::2.8.1"
  def scalaJsReact             = mvn"com.github.japgolly.scalajs-react::core::4.1.0"
  def scalaReflect(sv: String) = mvn"org.scala-lang:scala-reflect:$sv"
  def scalaXml                 = mvn"org.scala-lang.modules::scala-xml:2.5.0"
  def scalazCore               = mvn"org.scalaz::scalaz-core::${Versions.scalaz}"
  def scalazConcurrent         = mvn"org.scalaz::scalaz-concurrent:${Versions.scalaz}"
  def scodec                   = mvn"org.scodec::scodec-core:2.3.3"
  // Exposes dotty-cps-async's SIP-22 compatible interface as `scala.async.Async`, so that the
  // test sources' `import scala.async.Async.{async, await}` also works on Scala 3
  // (1.4.0 and later are built with Scala 3.9: only the test modules, built with
  // ScalaVersions.scala3Tests, can use them, see LatestScala3Module)
  def shimScalaAsync = mvn"io.github.dotty-cps-async::shim-scala-async:1.4.0"
  // stick to slf4j 1.x here, so that the interface module can be used from
  // applications relying on either slf4j 1.x or 2.x. slf4j-api is the only
  // unshaded dependency of the published interface module, so the version
  // declared here lands on the class path of its users: a 2.x one would make
  // applications still relying on a 1.x binding silently fall back to NOP.
  // Pinned in .scala-steward.conf too, so that it doesn't get bumped to 2.x.
  def slf4jApi = mvn"org.slf4j:slf4j-api:1.7.36"
  def slf4JNop = mvn"org.slf4j:slf4j-nop:2.0.20"
  def svm      = mvn"org.graalvm.nativeimage:svm:25.0.5.1"
  // stick to the 2.x line: tika 3.x is compiled for Java 11, and we still support Java 8.
  // Pinned in .scala-steward.conf too, so that it doesn't get bumped back to 3.x.
  def tika     = mvn"org.apache.tika:tika-core:2.9.4"
  def undertow = mvn"io.undertow:undertow-core:2.4.4.Final"
  def ujson    = mvn"com.lihaoyi::ujson:4.4.3"
  def utest    = mvn"com.lihaoyi::utest::0.9.5"
  // A timestamped snapshot, from central:maven-snapshots (see CsScalaModule#repositories)
  def versions = mvn"io.get-coursier::versions::0.7.1-20261221.200100-8"
  // plexus-archiver pulls it with the runtime scope, so only at run time: tests creating xz
  // archives need it at compile time, keep the version in sync with plexus-archiver's
  def xz      = mvn"org.tukaani:xz:1.13"
  def zstdJni = mvn"com.github.luben:zstd-jni:1.6.0-3"

  /** The async/await implementation the test sources are written against.
    *
    * scala-async is a Scala 2-only macro library. On Scala 3, [[shimScalaAsync]] provides the same
    * `scala.async.Async` object, backed by dotty-cps-async. That shim is only published for the
    * JVM, so the Scala.js modules (that are Scala 3 only) get the same alias from the `test-compat`
    * module of the build instead, and don't use this.
    */
  def asyncMvnDeps(scalaVersion: String) =
    if (!scalaVersion.startsWith("3.")) Seq(scalaAsync)
    else Seq(shimScalaAsync)
}
