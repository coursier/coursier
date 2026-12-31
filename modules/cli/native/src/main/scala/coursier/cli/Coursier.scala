package coursier.cli

import java.nio.file.Paths

import caseapp.core.app.CommandsEntryPoint
import caseapp.core.help.HelpFormat
import coursier.cache.internal.Console
import coursier.cli.internal.{ModuleFileName, PathUtil, WindowsMainArgs}
import coursier.cli.setup.Setup
import coursier.exec.Sigpipe

/** The Scala Native entry point.
  *
  * Has the commands of the JVM CLI, but for `server`, `vm-start`, and `vm-stop`, that need JVM-only
  * libraries.
  */
object Coursier extends CommandsEntryPoint {

  def progName = "cs"

  override def description =
    """|Coursier is the Scala application and artifact manager.
       |It can install Scala applications and setup your Scala development environment.
       |It can also download and cache artifacts from the web.""".stripMargin

  val commands = Seq(
    about.About,
    bootstrap.Bootstrap,
    cat.Cat,
    channel.Channel,
    config.Config,
    coursier.cli.complete.Complete,
    docker.DockerBuildCommand,
    docker.DockerPullCommand,
    docker.DockerRunCommand,
    fetch.Fetch,
    get.Get,
    install.Install,
    jvm.Java,
    jvm.JavaHome,
    launch.Launch,
    install.List,
    resolve.Resolve,
    search.Search,
    setup.Setup,
    version.Version,
    install.Uninstall,
    install.Update
  )

  override def enableCompleteCommand    = true
  override def enableCompletionsCommand = true

  private def isNonInstalledLauncherWindows: Boolean =
    ModuleFileName.get().exists(path => !PathUtil.isInPath(Paths.get(path)))

  /** Handles `-J-Dkey=value` arguments, that JVM launchers pass to the JVM
    *
    * Those after `--` are for the application being launched.
    */
  private[cli] def processJvmArgs(args: Array[String]): Array[String] = {
    val (ownArgs, appArgs) = args.span(_ != "--")
    val (jvmArgs, csArgs)  = ownArgs.partition(_.startsWith("-J"))
    for (jvmArg <- jvmArgs) {
      val arg = jvmArg.stripPrefix("-J")
      if (arg.startsWith("-D"))
        arg.stripPrefix("-D").split("=", 2) match {
          case Array(k)    => System.setProperty(k, "")
          case Array(k, v) => System.setProperty(k, v)
        }
      else
        System.err.println(s"Warning: ignoring unhandled -J argument: $jvmArg")
    }
    csArgs ++ appArgs
  }

  override def main(args: Array[String]): Unit = {

    // Get write errors rather than being killed when writing to closed sockets or pipes
    Sigpipe.handle()

    // for progress bars and colors on Windows
    Console.enableAnsiOutput()

    val csArgs = processJvmArgs(WindowsMainArgs.get(args))

    coursier.Resolve.proxySetup()

    if (csArgs.nonEmpty)
      super.main(csArgs)
    else if (isNonInstalledLauncherWindows)
      Setup.runStandalone()
    else {
      println(help.help(helpFormat, showHidden = false))
      sys.exit(1)
    }
  }

  override def helpFormat: HelpFormat =
    HelpFormat.default()
      .copy(sortedCommandGroups = Some(CommandGroup.order))
}
