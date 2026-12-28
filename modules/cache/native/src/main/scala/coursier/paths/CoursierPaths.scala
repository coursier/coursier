package coursier.paths

import java.io.File
import java.nio.file.{Path, Paths}
import java.util.Locale

import scala.scalanative.meta.LinktimeInfo

/** Scala Native counterpart of the `coursier.paths.CoursierPaths` Java class of the `paths` module.
  *
  * The JVM implementation gets its base directories from the `directories-jni` library, which is
  * JVM-only. The rules below are the ones `directories` implements for the platforms Scala Native
  * supports (XDG on Linux, `~/Library` on macOS, known folders on Windows).
  */
object CoursierPaths {

  private lazy val isMac: Boolean =
    Option(System.getProperty("os.name")).map(_.toLowerCase(Locale.ROOT)).exists(_.contains("mac"))

  private def isWindows: Boolean = LinktimeInfo.isWindows

  private def home: Path =
    Paths.get(Option(System.getProperty("user.home")).getOrElse(sys.env.getOrElse("HOME", ".")))

  private[paths] def xdgPath(envValue: String, fallback: String, homeDir: Path): Path =
    Option(envValue)
      .filter(_.nonEmpty)
      .map(Paths.get(_))
      // Per the XDG Base Directory Specification, relative paths must be ignored
      .filter(_.isAbsolute)
      .getOrElse(homeDir.resolve(fallback))

  private def xdg(envName: String, fallback: String): Path =
    xdgPath(System.getenv(envName), fallback, home)

  /** `{FOLDERID_LocalAppData}` or `{FOLDERID_RoamingAppData}`
    *
    * `directories` asks Windows for them. Their environment variables hold the same values, unless
    * someone changed them on purpose, in which case following them is fine too.
    */
  private def windowsKnownFolder(envName: String, fallback: String): Path =
    Option(System.getenv(envName))
      .filter(_.nonEmpty)
      .map(Paths.get(_))
      .filter(_.isAbsolute)
      .getOrElse(home.resolve(fallback))

  private def windowsLocalAppData: Path =
    windowsKnownFolder("LOCALAPPDATA", "AppData\\Local")
  private def windowsRoamingAppData: Path =
    windowsKnownFolder("APPDATA", "AppData\\Roaming")

  private def projectDir(
    name: String,
    macSubDir: String,
    xdgEnv: String,
    xdgFallback: String,
    windows: => Path
  ) =
    if (isWindows) windows
    else if (isMac) home.resolve(s"Library/$macSubDir/$name")
    else xdg(xdgEnv, xdgFallback).resolve(name.toLowerCase(Locale.ROOT))

  private def cacheDir(name: String): Path =
    projectDir(
      name,
      "Caches",
      "XDG_CACHE_HOME",
      ".cache",
      windowsLocalAppData.resolve(name).resolve("cache")
    )
  private def dataLocalDir(name: String): Path =
    projectDir(
      name,
      "Application Support",
      "XDG_DATA_HOME",
      ".local/share",
      windowsLocalAppData.resolve(name).resolve("data")
    )

  def computeCacheDirectoryFrom(env: String, prop: String, dirName: String): String =
    if (env != null) env
    else if (prop != null) prop
    else {
      val dir = cacheDir("Coursier").resolve(dirName)
      Util.createDirectories(dir)
      dir.toAbsolutePath.normalize().toString
    }

  private def computeCacheDirectory(envVar: String, propName: String, dirName: String): String =
    computeCacheDirectoryFrom(System.getenv(envVar), System.getProperty(propName), dirName)

  def cacheDirectoryPath(): Path =
    Paths.get(computeCacheDirectory("COURSIER_CACHE", "coursier.cache", "v1"))
      .toAbsolutePath.normalize()
  def cacheDirectory(): File = cacheDirectoryPath().toFile

  def archiveCacheDirectoryPath(): Path =
    Paths.get(computeCacheDirectory("COURSIER_ARCHIVE_CACHE", "coursier.archive.cache", "arc"))
      .toAbsolutePath.normalize()
  def archiveCacheDirectory(): File = archiveCacheDirectoryPath().toFile

  def priviledgedArchiveCacheDirectoryPath(): Path =
    Paths.get(computeCacheDirectory(
      "COURSIER_PRIVILEDGED_ARCHIVE_CACHE",
      "coursier.priviledged.archive.cache",
      "priv"
    )).toAbsolutePath.normalize()
  def priviledgedArchiveCacheDirectory(): File = priviledgedArchiveCacheDirectoryPath().toFile

  def digestBasedCacheDirectoryPath(): Path =
    Paths.get(computeCacheDirectory(
      "COURSIER_DIGEST_BASED_CACHE",
      "coursier.digest-based.cache",
      "digest"
    )).toAbsolutePath.normalize()
  def digestBasedCacheDirectory(): File = digestBasedCacheDirectoryPath().toFile

  def jvmCacheDirectoryPath(): Path =
    Paths.get(computeCacheDirectory("COURSIER_JVM_CACHE", "coursier.jvm.cache", "jvm"))
      .toAbsolutePath.normalize()
  def jvmCacheDirectory(): File = jvmCacheDirectoryPath().toFile

  private[paths] def defaultConfigDirectories(
    mac: Boolean,
    homeDir: Path,
    xdgConfigHome: String
  ): Array[Path] =
    if (mac)
      // Matches dev.dirs.ProjectDirectories on macOS, where configDir and preferenceDir differ
      Array(
        homeDir.resolve("Library/Application Support/Coursier").toAbsolutePath.normalize(),
        homeDir.resolve("Library/Preferences/Coursier").toAbsolutePath.normalize()
      )
    else
      Array(
        xdgPath(xdgConfigHome, ".config", homeDir)
          .resolve("coursier")
          .toAbsolutePath.normalize()
      )

  private def computeConfigDirectories(fromEnv: String, fromProps: String): Array[Path] = {
    val path = Option(fromEnv).orElse(Option(fromProps))
    path match {
      case Some(p) => Array(Paths.get(p).toAbsolutePath.normalize())
      case None =>
        if (isWindows)
          Array(
            windowsRoamingAppData.resolve("Coursier").resolve("config").toAbsolutePath.normalize()
          )
        else
          defaultConfigDirectories(isMac, home, System.getenv("XDG_CONFIG_HOME"))
    }
  }

  def configDirectoriesPaths(): Array[Path] =
    computeConfigDirectories(
      System.getenv("COURSIER_CONFIG_DIR"),
      System.getProperty("coursier.config-dir")
    )

  def configDirectoriesPaths(fromEnv: String, fromProps: String): Array[Path] =
    if (fromEnv == null && fromProps == null) configDirectoriesPaths()
    else computeConfigDirectories(fromEnv, fromProps)

  def configDirectories(): Array[File] =
    configDirectoriesPaths().map(_.toFile)

  def configDirectories(fromEnv: String, fromProps: String): Array[File] =
    configDirectoriesPaths(fromEnv, fromProps).map(_.toFile)

  def defaultConfigDirectory(): File     = configDirectories().head
  def defaultConfigDirectoryPath(): Path = configDirectoriesPaths().head

  def dataLocalDirectoryPath(): Path = {
    val path = Option(System.getenv("COURSIER_DATA_DIR"))
      .orElse(Option(System.getProperty("coursier.data-dir")))
      .map(Paths.get(_))
      .getOrElse(dataLocalDir("Coursier"))
    path.toAbsolutePath.normalize()
  }
  def dataLocalDirectory(): File = dataLocalDirectoryPath().toFile

  def projectCacheDirectoryPath(): Path = cacheDir("Coursier")
  def projectCacheDirectory(): File     = projectCacheDirectoryPath().toFile

  def scalaConfigFile(fromEnv: String, fromProps: String): Path =
    Option(fromEnv).filter(_.nonEmpty)
      .orElse(Option(fromProps).filter(_.nonEmpty))
      .map(Paths.get(_))
      .getOrElse(dataLocalDir("ScalaCli").resolve("secrets/config.json"))

  def scalaConfigFile(): Path =
    scalaConfigFile(System.getenv("SCALA_CLI_CONFIG"), System.getProperty("scala-cli.config"))

}
