package coursier.cache

import coursier.credentials.{
  Credentials,
  DirectCredentials,
  FileCredentials,
  GitHubTokenCredentials,
  Password
}
import coursier.parse.{CachePolicyParser, CredentialsParser}
import coursier.util.{EnvEntry, EnvValues}

import java.io.File
import java.net.URI
import java.nio.file.{Path, Paths}

import scala.cli.config.{ConfigDb, Keys, Secret}
import scala.concurrent.duration.{Duration, DurationInt, FiniteDuration}
import scala.util.{Failure, Success, Try}

/** Helpers meant to help compute default cache-related parameters, with the environment and Java
  * properties read from possibly non-standard locations
  *
  * The computed values then have to be passed manually to `coursier.Resolve`, `coursier.Fetch`,
  * `FileCache`, etc.
  */
object CacheEnv {

  /** Env var and Java prop names for the main cache location */
  val cache = EnvEntry("COURSIER_CACHE", "coursier.cache")

  /** Env var and Java prop names for the archive cache location */
  val archiveCache = EnvEntry("COURSIER_ARCHIVE_CACHE", "coursier.archive.cache")

  /** Env var and Java prop names for the cache server */
  val server = EnvEntry("COURSIER_CACHE_SERVER", "coursier.cache.server")

  /** Env var and Java prop names for the cache server user */
  val serverUser = EnvEntry("COURSIER_CACHE_SERVER_USER", "coursier.cache.server.user")

  /** Env var and Java prop names for the cache server password */
  val serverPassword = EnvEntry("COURSIER_CACHE_SERVER_PASSWORD", "coursier.cache.server.password")

  /** Env var and Java prop names for credentials */
  val credentials = EnvEntry("COURSIER_CREDENTIALS", "coursier.credentials")

  /** Env var and Java prop names for the Scala configuration file */
  val scalaCliConfig = EnvEntry("SCALA_CLI_CONFIG", "scala-cli.config")

  /** Env var and Java prop names for the cache TTL */
  val ttl = EnvEntry("COURSIER_TTL", "coursier.ttl")

  /** Env var and Java prop names for the maximum HTTP Retry-After duration */
  val maxHttpRetryAfter = EnvEntry(
    "COURSIER_MAX_HTTP_RETRY_AFTER",
    "coursier.max-http-retry-after"
  )

  /** Env var and Java prop names for how long an artifact may spend being rate limited */
  val maxThrottleWait = EnvEntry(
    "COURSIER_MAX_THROTTLE_WAIT",
    "coursier.max-throttle-wait"
  )

  /** Env var and Java prop names for the HTTP connect timeout */
  val connectTimeout = EnvEntry("COURSIER_CONNECT_TIMEOUT", "coursier.connect-timeout")

  /** Env var and Java prop names for the HTTP read timeout */
  val readTimeout = EnvEntry("COURSIER_READ_TIMEOUT", "coursier.read-timeout")

  /** Env var and Java prop names for HTTP request debugging */
  val httpDebug = EnvEntry("COURSIER_HTTP_DEBUG", "coursier.http.debug")

  /** Env var and Java prop names for the checksum types to check
    *
    * A comma-separated list such as `SHA-256,SHA-1,none`, see [[parseChecksums]].
    */
  val checksums = EnvEntry("COURSIER_CHECKSUMS", "coursier.checksums")

  /** Env var and Java prop names for the cache policies */
  val cachePolicy = EnvEntry("COURSIER_MODE", "coursier.mode")

  /** Env var and Java prop names for the coursier configuration directory (prefer alternatives) */
  val configDir = EnvEntry("COURSIER_CONFIG_DIR", "coursier.config-dir")

  /** Computes the default main cache location from the passed env var and Java property */
  def defaultCacheLocation(values: EnvValues): Path =
    Paths.get(
      coursier.paths.CoursierPaths.computeCacheDirectoryFrom(
        values.env.orNull,
        values.prop.orNull,
        "v1"
      )
    )

  /** Computes the default archive cache location from the passed env var and Java property */
  def defaultArchiveCacheLocation(values: EnvValues): Path =
    Paths.get(
      coursier.paths.CoursierPaths.computeCacheDirectoryFrom(
        values.env.orNull,
        values.prop.orNull,
        "arc"
      )
    )

  /** Computes the default cache server address from the passed env var and Java property */
  def defaultServerAddress(values: EnvValues): Option[String] =
    values.env.map(_.trim).filter(_.nonEmpty)
      .orElse(values.prop.map(_.trim).filter(_.nonEmpty))

  /** Computes the default cache server Basic auth from the passed env vars and Java properties */
  def defaultServerBasicAuth(
    userValues: EnvValues,
    passwordValues: EnvValues
  ): Option[Secret[String]] = {
    val userOpt     = userValues.env.orElse(userValues.prop)
    val passwordOpt = passwordValues.env.orElse(passwordValues.prop)
    if (userOpt.isEmpty && passwordOpt.isEmpty)
      None
    else
      Some(Secret((userOpt.toSeq ++ passwordOpt.toSeq).mkString(":")))
  }

  private def isPropFile(s: String) =
    s.startsWith("/") || s.startsWith("file:")

  /** Computes the default credentials from the passed env vars and Java properties */
  def defaultCredentials(
    credentialsValues: EnvValues,
    scalaCliConfig: EnvValues,
    configDirValues: EnvValues
  ): Seq[Credentials] = {
    val credentialPropOpt = credentialsValues.env
      .orElse(credentialsValues.prop)
      .map(s => s.dropWhile(_.isSpaceChar))
    val legacyCredentials =
      if (credentialPropOpt.isEmpty) {
        // Warn if those files have group and others read permissions?
        val configDirs = coursier.paths.CoursierPaths.configDirectories(
          configDirValues.env.orNull,
          configDirValues.prop.orNull
        ).toSeq
        val mainCredentialsFiles =
          configDirs.map(configDir => new File(configDir, "credentials.properties"))
        val otherFiles = {
          // delay listing files until credentials are really needed?
          val dirs = configDirs.map(configDir => new File(configDir, "credentials"))
          val files = dirs.flatMap { dir =>
            val listOrNull = dir.listFiles { (dir, name) =>
              !name.startsWith(".") && name.endsWith(".properties")
            }
            Option(listOrNull).toSeq.flatten
          }
          Option(files).toSeq.flatten.map { f =>
            FileCredentials(f.getAbsolutePath, optional = true) // non optional?
          }
        }
        mainCredentialsFiles.map(f => FileCredentials(f.getAbsolutePath, optional = true)) ++
          otherFiles
      }
      else
        credentialPropOpt
          .toSeq
          .flatMap {
            case path if isPropFile(path) =>
              // hope Windows users can manage to use file:// URLs fine
              val path0 =
                if (path.startsWith("file:"))
                  new File(new URI(path)).getAbsolutePath
                else
                  path
              Seq(FileCredentials(path0, optional = true))
            case s =>
              CredentialsParser.parseSeq(s).either.toSeq.flatten
          }

    val configPaths       = defaultConfFiles(scalaCliConfig)
    val configCredentials = configPaths.flatMap(credentialsFromConfig)

    configCredentials ++ legacyCredentials
  }

  /** Credentials for GitHub Packages, from a GitHub token in the environment, if any
    *
    * See [[coursier.credentials.GitHubTokenCredentials]]: the token is read from `GITHUB_TOKEN`, or
    * `GH_TOKEN`, it's only sent to `https://maven.pkg.github.com`, and only if no other credentials
    * match.
    */
  def githubTokenCredentials(env: String => Option[String]): Seq[Credentials] =
    GitHubTokenCredentials.fromEnv(env).toSeq

  def credentialsFromConfig(configPath: Path): Seq[Credentials] = {
    val configDb = ConfigDb.open(configPath).fold(e => throw new Exception(e), identity)
    configDb.get(Keys.repositoryCredentials).fold(
      e => throw new Exception(e),
      _.getOrElse(Nil).map { c =>
        DirectCredentials(
          c.host,
          c.user.map(_.get().value),
          c.password.map(p => Password(p.get().value)),
          c.realm,
          c.optional.getOrElse(DirectCredentials.defaultOptional),
          c.matchHost.getOrElse(DirectCredentials.defaultMatchHost),
          // not sure about the default value here
          c.httpsOnly.getOrElse(DirectCredentials.defaultHttpsOnly),
          // not sure either about this one
          c.passOnRedirect.getOrElse(DirectCredentials.defaultPassOnRedirect)
        )
      }
    )
  }

  /** Computes the default Scala config file location from the passed env var and Java property */
  def defaultConfFiles(values: EnvValues): Seq[Path] =
    Seq(coursier.paths.CoursierPaths.scalaConfigFile(values.env.orNull, values.prop.orNull))

  /** Computes the default cache TTL from the passed env var and Java property */
  def defaultTtl(values: EnvValues): Option[Duration] = {
    val fromEnv   = values.env.flatMap(parseDuration(_).toOption)
    def fromProps = values.prop.flatMap(parseDuration(_).toOption)
    def default   = 24.hours

    fromEnv
      .orElse(fromProps)
      .orElse(Some(default))
  }

  /** Computes the maximum HTTP Retry-After duration from the passed env var and Java property */
  def defaultMaxHttpRetryAfter(values: EnvValues): Option[FiniteDuration] = {
    val fromEnv = values.env.flatMap(parseDuration(_).toOption).collect {
      case duration: FiniteDuration => duration
    }
    def fromProps = values.prop.flatMap(parseDuration(_).toOption).collect {
      case duration: FiniteDuration => duration
    }
    def default = if (System.getenv("CI") == null) 5.seconds else 1.minute

    fromEnv
      .orElse(fromProps)
      .orElse(Some(default))
  }

  /** Computes the maximum total rate limit wait from the passed env var and Java property */
  def defaultMaxThrottleWait(values: EnvValues): Option[FiniteDuration] = {
    val fromEnv = values.env.flatMap(parseDuration(_).toOption).collect {
      case duration: FiniteDuration => duration
    }
    def fromProps = values.prop.flatMap(parseDuration(_).toOption).collect {
      case duration: FiniteDuration => duration
    }
    // CI runs are where being turned away for minutes is both most likely and most worth sitting
    // out - there is no one there to re-run the build
    def default = if (System.getenv("CI") == null) 1.minute else 5.minutes

    fromEnv
      .orElse(fromProps)
      .orElse(Some(default))
  }

  /** Computes the HTTP connect timeout from the passed env var and Java property
    *
    * `Duration.Zero` disables the timeout, like it does on `java.net.URLConnection` itself.
    */
  def defaultConnectTimeout(values: EnvValues): Option[FiniteDuration] =
    timeout(values, default = 30.seconds)

  /** Computes the HTTP read timeout from the passed env var and Java property
    *
    * This is the maximum time a single read is allowed to take, not the maximum duration of a
    * download, so it can stay well under how long a large artifact takes to fetch.
    *
    * `Duration.Zero` disables the timeout, like it does on `java.net.URLConnection` itself.
    */
  def defaultReadTimeout(values: EnvValues): Option[FiniteDuration] =
    timeout(values, default = 1.minute)

  private def timeout(values: EnvValues, default: FiniteDuration): Option[FiniteDuration] = {
    val fromEnv   = values.env.flatMap(parseDuration(_).toOption)
    def fromProps = values.prop.flatMap(parseDuration(_).toOption)

    fromEnv
      .orElse(fromProps)
      .getOrElse(default) match {
      case duration: FiniteDuration if duration > Duration.Zero => Some(duration)
      // both Duration.Zero and infinite durations mean "wait as long as it takes"
      case _ => None
    }
  }

  private[coursier] def parseDuration(s: String): Either[Throwable, Duration] =
    if (s.nonEmpty && s.forall(_ == '0'))
      Right(Duration.Zero)
    else
      Try(Duration(s)) match {
        case Success(s) => Right(s)
        case Failure(t) => Left(t)
      }

  private[coursier] val noEnvCachePolicies = Seq(
    // first, try to update changing artifacts that were previously downloaded (follows TTL)
    CachePolicy.LocalUpdateChanging,
    // lastly, try to download what's missing
    CachePolicy.FetchMissing
  )

  /** Whether HTTP request debugging is enabled by the passed env var and Java property
    *
    * Accepts the same spellings as `COURSIER_PROGRESS`: `true`, `1`, `enable` turn it on, anything
    * else leaves it off.
    */
  def defaultHttpDebug(values: EnvValues): Boolean =
    values.env.orElse(values.prop).map(_.trim.toLowerCase(java.util.Locale.ROOT)).exists {
      case "true" | "1" | "enable" | "enabled" => true
      case _                                   => false
    }

  /** Computes the default cache policies from the passed env var and Java property */
  def defaultCachePolicies(values: EnvValues): Seq[CachePolicy] = {

    def fromOption(value: Option[String], description: String): Option[Seq[CachePolicy]] =
      value.filter(_.nonEmpty).flatMap {
        str =>
          CachePolicyParser.cachePolicies(str, noEnvCachePolicies).either match {
            case Right(Seq()) =>
              Console.err.println(
                s"Warning: no mode found in $description, ignoring it."
              )
              None
            case Right(policies) =>
              Some(policies)
            case Left(_) =>
              Console.err.println(
                s"Warning: unrecognized mode in $description, ignoring it."
              )
              None
          }
      }

    val fromEnv = fromOption(
      values.env,
      s"${cachePolicy.envName} environment variable"
    )

    def fromProps = fromOption(
      values.prop,
      s"Java property ${cachePolicy.propName}"
    )

    fromEnv
      .orElse(fromProps)
      .getOrElse(noEnvCachePolicies)
  }

  /** Parses a comma-separated list of checksum types, such as `SHA-256,SHA-1,none`
    *
    * Types are tried in order, and the first one available for an artifact is the one checked. A
    * trailing `none` accepts artifacts that have none of the listed checksums - without it, a
    * missing checksum is an error. Known names are normalized (`sha256` becomes `SHA-256`), so that
    * they match the keys of `Artifact#checksumUrls`.
    */
  def parseChecksums(input: String): Seq[Option[String]] =
    input
      .split(',')
      .toSeq
      .map(_.trim)
      .filter(_.nonEmpty)
      .map { value =>
        value.toLowerCase(java.util.Locale.ROOT).filter(_ != '-') match {
          case "none"   => None
          case "md5"    => Some("MD5")
          case "sha1"   => Some("SHA-1")
          case "sha256" => Some("SHA-256")
          case "sha512" => Some("SHA-512")
          case _        => Some(value)
        }
      }
      .distinct

  /** Computes the default checksum types from the passed env var and Java property */
  def defaultChecksums(values: EnvValues): Seq[Option[String]] = {
    val fromEnv   = values.env.map(parseChecksums).filter(_.nonEmpty)
    def fromProps = values.prop.map(parseChecksums).filter(_.nonEmpty)
    // Check SHA-1 if available, else be fine with no checksum
    def default = Seq(Some("SHA-1"), None)

    fromEnv
      .orElse(fromProps)
      .getOrElse(default)
  }
}
