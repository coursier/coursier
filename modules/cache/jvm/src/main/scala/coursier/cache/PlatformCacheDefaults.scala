package coursier.cache

import scala.cli.config.Secret

/** The part of [[CacheDefaults]] that leans on Scala CLI's config types, which are JVM-only. */
abstract class PlatformCacheDefaults {

  lazy val cacheServerBasicAuth: Option[Secret[String]] =
    CacheEnv.defaultServerBasicAuth(
      CacheEnv.serverUser.read(),
      CacheEnv.serverPassword.read()
    )

}
