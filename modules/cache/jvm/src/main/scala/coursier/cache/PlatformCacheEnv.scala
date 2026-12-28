package coursier.cache

import java.nio.file.Path

import coursier.credentials.{Credentials, DirectCredentials, Password}
import coursier.util.EnvValues

import scala.cli.config.{ConfigDb, Keys, Secret}

/** The part of [[CacheEnv]] that reads Scala CLI's configuration file, or uses its config types -
  * its config library is JVM-only.
  */
abstract class PlatformCacheEnv {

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

}
