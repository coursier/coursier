package coursier.clitests

import java.io.File

import scala.io.Codec
import scala.util.Properties

object LauncherTestUtil {

  lazy val launcher = {
    val path = sys.props.getOrElse(
      "coursier-test-launcher",
      sys.error("Java property coursier-test-launcher not set")
    )
    if (path.startsWith("./") || path.startsWith(".\\"))
      os.Path(path, os.pwd).toString
    else
      path
  }

  // Unlike launcher, this one never consists in a coursier bootstrap
  // It can be put in PATH as "cs", and be used by bootstraps when they read config files (by shelling out to it)
  lazy val assembly = {
    val path = sys.props.getOrElse(
      "coursier-test-assembly",
      sys.error("Java property coursier-test-assembly not set")
    )
    os.Path(path, os.pwd)
  }

  lazy val isNative = {
    val value = sys.props.getOrElse(
      "coursier-test-is-native",
      sys.error("Java property coursier-test-is-native not set")
    )
    java.lang.Boolean.parseBoolean(value)
  }

  lazy val isScalaNative =
    java.lang.Boolean.getBoolean("coursier-test-is-scala-native")

  lazy val isNativeStatic = {
    val value = sys.props.getOrElse(
      "coursier-test-is-native-static",
      sys.error("Java property coursier-test-is-native-static not set")
    )
    java.lang.Boolean.parseBoolean(value)
  }

  lazy val isStandalone = {
    val value = sys.props.getOrElse(
      "coursier-test-is-standalone",
      sys.error("Java property coursier-test-is-standalone not set")
    )
    java.lang.Boolean.parseBoolean(value)
  }

  lazy val launcherDir = {
    val path = sys.props.getOrElse(
      "coursier-test-launcher-dir",
      sys.error("Java property coursier-test-launcher-dir not set")
    )
    os.Path(path, os.pwd)
  }

  lazy val launcherSubPath = {
    val path = sys.props.getOrElse(
      "coursier-test-launcher-sub-path",
      sys.error("Java property coursier-test-launcher-sub-path not set")
    )
    os.SubPath(path)
  }

  private lazy val pathExt = Option(System.getenv("pathext"))
    .toSeq
    .flatMap(_.split(File.pathSeparator))
  def adaptCommandName(name: String, directory: File): String =
    if (Properties.isWin && pathExt.nonEmpty && (name.startsWith("./") || name.startsWith(".\\")))
      pathExt
        .iterator
        .map(ext => new File(directory, name + ext))
        .filter(_.canExecute())
        .map(_.getCanonicalPath)
        .find(_ => true)
        .getOrElse(name)
    else
      name
  private def adaptArgs(args: Seq[String], directory: File): Seq[String] =
    args match {
      case Seq(h, t @ _*) => adaptCommandName(h, directory) +: t
      case _              => args
    }

  def output(
    args: Seq[String],
    keepErrorOutput: Boolean,
    directory: File,
    extraEnv: Map[String, String]
  ): String =
    os.proc(adaptArgs(args, directory))
      .call(
        cwd = os.Path(directory, os.pwd),
        stderr = if (keepErrorOutput) os.Pipe else os.Inherit,
        mergeErrIntoOut = keepErrorOutput,
        env = extraEnv
      )
      .out.text(Codec.default)

  def output(
    args: Seq[String],
    keepErrorOutput: Boolean,
    directory: File
  ): String =
    os.proc(adaptArgs(args, directory))
      .call(
        cwd = os.Path(directory, os.pwd),
        stderr = if (keepErrorOutput) os.Pipe else os.Inherit,
        mergeErrIntoOut = keepErrorOutput
      )
      .out.text(Codec.default)

  def run(
    args: Seq[String],
    directory: File
  ): Unit =
    os.proc(adaptArgs(args, directory))
      .call(cwd = os.Path(directory, os.pwd))
}
