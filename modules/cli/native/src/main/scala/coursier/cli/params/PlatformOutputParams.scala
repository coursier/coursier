package coursier.cli.params

import coursier.cache.CacheLogger
import coursier.cli.internal.LineLogger

object PlatformOutputParams {

  /** `byFileType` and the progress-bar knobs need `coursier.cache.loggers`, which is JVM-only -
    * [[LineLogger]] is the only display here.
    */
  def logger(params: OutputParams, byFileType: Boolean): CacheLogger =
    new LineLogger(
      logChanging = params.logChanging,
      logPickedVersions = params.logPickedVersions,
      quiet = params.verbosity == -1 || Option(System.getenv("CI")).nonEmpty
    )
}
