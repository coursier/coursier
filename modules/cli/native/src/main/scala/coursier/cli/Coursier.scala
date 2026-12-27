package coursier.cli

import caseapp.core.app.CommandsEntryPoint
import caseapp.core.help.HelpFormat

import scala.scalanative.libc.signal
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.signal.SIGPIPE

/** The Scala Native entry point.
  *
  * Only has the commands that need the `core`, `cache`, and `coursier` modules, and the channel and
  * app descriptor parts of `install`: the other ones depend on modules that are JVM-only for now.
  */
object Coursier extends CommandsEntryPoint {

  def progName = "cs"

  override def description =
    "Coursier is the Scala application and artifact manager. " +
      "This launcher only has some of its commands for now."

  val commands = Seq(
    cat.Cat,
    channel.Channel,
    config.Config,
    coursier.cli.complete.Complete,
    fetch.Fetch,
    get.Get,
    resolve.Resolve,
    search.Search,
    version.Version
  )

  override def enableCompleteCommand    = true
  override def enableCompletionsCommand = true

  /** Handles `-J-Dkey=value` arguments, that JVM launchers pass to the JVM */
  private def processJvmArgs(args: Array[String]): Array[String] = {
    val (jvmArgs, csArgs) = args.partition(_.startsWith("-J"))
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
    csArgs
  }

  override def main(args: Array[String]): Unit = {

    // Get write errors rather than being killed when writing to closed sockets or pipes
    if (!LinktimeInfo.isWindows)
      signal.signal(SIGPIPE, signal.SIG_IGN)

    val csArgs = processJvmArgs(args)

    coursier.Resolve.proxySetup()

    if (csArgs.isEmpty) {
      println(help.help(helpFormat, showHidden = false))
      sys.exit(1)
    }
    else
      super.main(csArgs)
  }

  override def helpFormat: HelpFormat =
    HelpFormat.default()
      .copy(sortedCommandGroups = Some(CommandGroup.order))
}
