package coursier.cli.cache

import caseapp.core.RemainingArgs
import coursier.cache.{CacheDefaults, CacheUsage}
import coursier.cli.CoursierCommand

import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit

object CachePrune extends CoursierCommand[CachePruneOptions] {

  override def names = List(
    List("cache", "prune"),
    List("cache-prune")
  )

  def run(options: CachePruneOptions, args: RemainingArgs): Unit = {
    if (args.all.nonEmpty) {
      System.err.println(s"Unexpected arguments: ${args.all.mkString(" ")}")
      sys.exit(1)
    }

    val location = options.cache.map(new File(_)).getOrElse(CacheDefaults.location)

    val olderThan = options.olderThan.map(_.trim).filter(_.nonEmpty) match {
      case None => CachePrune.defaultOlderThan
      case Some(s) =>
        CacheDefaults.parseDuration(s) match {
          case Left(e) =>
            System.err.println(s"Parsing --older-than: ${e.getMessage}")
            sys.exit(1)
          case Right(d) if !d.isFinite =>
            System.err.println("--older-than must be a finite duration")
            sys.exit(1)
          case Right(d) => d
        }
    }

    val cutoff = Instant.now().minus(olderThan.toMillis, ChronoUnit.MILLIS)
    val result = CacheUsage.prune(location.toPath, cutoff, options.dryRun)

    val verb = if (options.dryRun) "Would remove" else "Removed"
    println(
      f"$verb ${result.removedFiles} files (${result.removedBytes / 1024.0 / 1024.0}%.1f MiB) " +
        s"unused for more than $olderThan from $location"
    )
  }

  private def defaultOlderThan = scala.concurrent.duration.Duration(30L, "days")
}
