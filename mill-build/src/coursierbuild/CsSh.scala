package coursierbuild

import java.io.File
import java.net.{ServerSocket, Socket}

import scala.util.matching.Regex
import scala.util.{Properties, Try}

/** Helpers around the standalone `cs.sh` launcher script, at the root of this repository */
object CsSh extends VersionPin {

  def relPath      = os.sub / "cs.sh"
  def what         = "CS_VERSION"
  def branchPrefix = "update-cs-sh"
  def taskName     = "updateCsShVersion"

  def title(newVersion: String) =
    s"Update cs.sh to $newVersion"

  protected def versionRegex: Regex =
    """(?m)^(CS_VERSION=)"([^"]*)"$""".r

  /** Command running a bash able to run `cs.sh`
    *
    * On Windows, `bash` on the `PATH` is usually the WSL one, from `System32`, that can't run
    * `cs.sh` (and errors out straightaway if no distribution is installed). We use the bash of Git
    * for Windows instead, like GitHub Actions does for its `bash` shell.
    */
  private lazy val bashCommand: String =
    if (Properties.isWin) {
      val programFiles = sys.env.getOrElse("ProgramFiles", """C:\Program Files""")
      val gitBash      = os.Path(programFiles) / "Git" / "bin" / "bash.exe"
      val fromPath = sys.env
        .getOrElse("PATH", "")
        .split(File.pathSeparator)
        .iterator
        .filter(_.nonEmpty)
        .flatMap(dir => Try(os.Path(dir)).toOption.iterator)
        .filter(dir => !dir.segments.exists(_.equalsIgnoreCase("System32")))
        .map(_ / "bash.exe")
      (Iterator(gitBash) ++ fromPath)
        .find(os.isFile(_))
        .map(_.toString)
        .getOrElse {
          sys.error("No bash found, cs.sh needs the bash of Git for Windows to run")
        }
    }
    else "bash"

  /** Base cache directory of coursier, holding its cache (`v1`) and archive cache (`arc`), for a
    * given home directory
    */
  private def cacheHome(homeDir: os.Path): os.Path =
    if (Properties.isWin) homeDir / "AppData" / "Local" / "Coursier" / "cache"
    else if (Properties.isMac) homeDir / "Library" / "Caches" / "Coursier"
    else homeDir / ".cache" / "coursier"

  /** Environment variables pointing coursier, and `cs.sh`, at a given home directory
    *
    * This also unsets the variables of the environment that would make them use other directories,
    * or a cache server.
    */
  private def homeEnv(homeDir: os.Path): Map[String, String] = {
    val home =
      if (Properties.isWin) Map("LOCALAPPDATA" -> (homeDir / "AppData" / "Local").toString)
      else Map("HOME"                          -> homeDir.toString)
    val unset = Seq(
      "COURSIER_CACHE",
      "COURSIER_ARCHIVE_CACHE",
      "COURSIER_CACHE_SERVER",
      "COURSIER_CACHE_SERVER_USER",
      "COURSIER_CACHE_SERVER_PASSWORD",
      "XDG_CACHE_HOME"
    )
    // os-lib removes the variables whose value is null
    home ++ unset.map(_ -> (null: String))
  }

  private def freePort(): Int = {
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()
  }

  private def waitForPort(port: Int, process: os.SubProcess): Unit = {
    val deadline  = System.currentTimeMillis() + 60000L
    var connected = false
    while (!connected) {
      if (!process.isAlive())
        sys.error(s"Cache server exited with code ${process.exitCode()}")
      if (System.currentTimeMillis() > deadline)
        sys.error(s"Timeout while waiting for the cache server to listen on port $port")
      connected = Try(new Socket("localhost", port).close()).isSuccess
      if (!connected)
        Thread.sleep(200L)
    }
  }

  /** Checks that `cs.sh` downloads and runs the coursier version it pins
    *
    * This checks it both on its own, and with a cache server (`COURSIER_CACHE_SERVER`), started
    * with the launcher `cs.sh` downloaded on its own.
    *
    * @param csSh
    *   Path to the `cs.sh` script to test
    * @param fetchModule
    *   A module, like `"org:name:version"`, that `cs.sh` is asked to fetch
    * @param workDir
    *   Directory to work in, home directories are created under it, so that `cs.sh` starts from an
    *   empty launcher cache
    * @param versionOverride
    *   If set, test a copy of `cs.sh` pinning that version, rather than `cs.sh` itself
    */
  def test(
    csSh: os.Path,
    fetchModule: String,
    workDir: os.Path,
    versionOverride: Option[String] = None
  ): Unit = {

    // Start from an empty cache, so that the first run below actually downloads the cs launcher,
    // and so that we don't add it to the coursier cache shared with the other CI jobs.
    os.remove.all(workDir)
    os.makeDir.all(workDir)

    val script = versionOverride match {
      case None => csSh
      case Some(newVersion) =>
        val dest = workDir / csSh.last
        os.write(dest, withVersion(os.read(csSh), newVersion))
        dest
    }

    val pinnedVersion = version(script)
    System.err.println(s"cs.sh has CS_VERSION=$pinnedVersion")
    // the nightly release gets new launchers pushed to it, so we can't tell beforehand
    // which version they are going to report
    val expectedVersionOpt = Some(pinnedVersion).filter(_ != "nightly")

    // cs.sh is a bash script, and can't be run as is on Windows
    val csShArg =
      if (Properties.isWin) script.toString.replace("\\", "/")
      else script.toString

    def checkCsSh(
      name: String,
      homeDir: os.Path,
      extraEnv: Map[String, String],
      expectedDownloadMessage: String,
      expectedFetchDir: Option[os.Path]
    ): Unit = {
      os.makeDir.all(homeDir)
      val env = homeEnv(homeDir) ++ extraEnv

      def checkVersion(step: String): String = {
        val res = os.proc(bashCommand, csShArg, "version").call(
          cwd = workDir,
          env = env,
          stdout = os.Pipe,
          stderr = os.Pipe,
          check = false
        )
        val output = res.out.trim()
        System.err.print(res.err.text())
        if (res.exitCode != 0)
          sys.error(s"$name, $step: cs.sh exited with code ${res.exitCode}")
        for (expectedVersion <- expectedVersionOpt if output != expectedVersion)
          sys.error(s"$name, $step: expected cs.sh to run coursier $expectedVersion, got '$output'")
        if (output.isEmpty)
          sys.error(s"$name, $step: cs.sh printed no coursier version")
        System.err.println(s"OK ($name, $step): cs.sh runs coursier $output")
        res.err.text()
      }

      val firstRunOutput = checkVersion("first run")
      if (!firstRunOutput.contains(expectedDownloadMessage))
        sys.error(
          s"$name: expected the first cs.sh run to download the cs launcher " +
            s"('$expectedDownloadMessage')"
        )

      val secondRunOutput = checkVersion("second run")
      if (secondRunOutput.contains("Downloading"))
        sys.error(
          s"$name: expected the second cs.sh run to use the cs launcher cached by the first one"
        )
      System.err.println(s"OK ($name, second run): cs.sh used the cached cs launcher")

      // check that arguments are passed to the cs launcher, and that it can actually run things
      val fetchOutput = os.proc(bashCommand, csShArg, "fetch", fetchModule).call(
        cwd = workDir,
        env = env,
        stdin = os.Inherit,
        stderr = os.Inherit
      ).out.lines().filter(_.nonEmpty)
      System.err.println(fetchOutput.mkString(System.lineSeparator()))
      for (dir <- expectedFetchDir) {
        val outside = fetchOutput.filter(f => !os.Path(f).startsWith(dir))
        if (fetchOutput.isEmpty || outside.nonEmpty)
          sys.error(s"$name: expected cs.sh fetch to get files under $dir, got $fetchOutput")
      }
      System.err.println(s"OK ($name): cs.sh fetch $fetchModule")
    }

    val directHome = workDir / "home"
    // the cs launcher gets its home directory from the system rather than from HOME, so its own
    // downloads here go to the actual coursier cache
    checkCsSh("direct", directHome, Map.empty, "Downloading", None)

    // cs.sh extracts the launcher in the archive cache
    val launchers = os.walk(cacheHome(directHome) / "arc")
      .filter(p => os.isFile(p) && p.last.startsWith("cs-"))
    val launcher = launchers match {
      case Seq(launcher) => launcher
      case _ => sys.error(s"Expected one cs launcher in the archive cache, found $launchers")
    }

    // The cache server downloads things in a cache of its own, shared with its clients, that
    // COURSIER_CACHE points them at, like a cache server sharing its cache with a sandbox would.
    // cs.sh mustn't write anything there.
    val serverHome  = workDir / "server-home"
    val serverCache = cacheHome(serverHome) / "v1"
    os.makeDir.all(serverCache)
    val port     = freePort()
    val user     = "cs-sh-user"
    val password = "cs-sh-password"
    val server = os.proc(
      launcher,
      "server",
      "--host",
      "localhost",
      "--port",
      port.toString,
      "--user",
      s"value:$user",
      "--password",
      s"value:$password",
      "--cache",
      serverCache
    ).spawn(
      cwd = workDir,
      env = homeEnv(directHome),
      stdin = os.Inherit,
      stdout = os.Inherit,
      stderr = os.Inherit
    )
    try {
      waitForPort(port, server)
      checkCsSh(
        "cache server",
        serverHome,
        Map(
          "COURSIER_CACHE"                 -> serverCache.toString,
          "COURSIER_CACHE_SERVER"          -> s"http://localhost:$port",
          "COURSIER_CACHE_SERVER_USER"     -> user,
          "COURSIER_CACHE_SERVER_PASSWORD" -> password
        ),
        "via the coursier cache server",
        Some(serverCache)
      )
    }
    finally {
      server.destroy()
      server.join()
    }

    val launcherArchives = os.walk(serverCache)
      .filter(p => os.isFile(p) && p.last == (launcher / os.up).last)
    if (launcherArchives.isEmpty)
      sys.error(s"Expected the cache server to have downloaded the cs launcher in $serverCache")
    val unexpected = os.walk(serverCache)
      .filter(p => p.last.contains(".tmp-") || p.last == launcher.last)
    if (unexpected.nonEmpty)
      sys.error(s"cs.sh wrote in the cache of the cache server: ${unexpected.mkString(", ")}")
    System.err.println("OK (cache server): cs.sh left the cache of the cache server alone")

    // check that concurrent runs starting from an empty cache don't step on each other's toes
    // (they used to download and extract the launcher at the same temporary paths)
    val concurrentHomeDir = workDir / "concurrent-home"
    os.makeDir.all(concurrentHomeDir)
    val concurrentRuns = (1 to 3).map { _ =>
      os.proc(bashCommand, csShArg, "version").spawn(
        cwd = workDir,
        env = homeEnv(concurrentHomeDir),
        stdout = os.Pipe,
        mergeErrIntoOut = true
      )
    }
    val concurrentOutputs = concurrentRuns.map { proc =>
      val output = proc.stdout.text()
      proc.join()
      (proc.exitCode(), output)
    }
    for (((exitCode, output), idx) <- concurrentOutputs.zipWithIndex if exitCode != 0) {
      System.err.print(output)
      sys.error(s"Concurrent cs.sh run #${idx + 1} failed (exit code $exitCode)")
    }
    System.err.println(
      s"OK: ${concurrentRuns.length} concurrent cs.sh runs from an empty cache succeeded"
    )
  }
}
