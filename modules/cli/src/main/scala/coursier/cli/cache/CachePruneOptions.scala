package coursier.cli.cache

import caseapp.core.help.Help
import caseapp.core.parser.Parser
import caseapp.{HelpMessage, ValueDescription}

// format: off
@HelpMessage(
  "Remove the files of the cache that weren't used for a while.\n" +
  "\n" +
  "Coursier records when the files of each directory of the cache were last fetched. This removes " +
  "the directories that weren't used for longer than --older-than. For directories without such " +
  "a record (used by older versions of coursier only), the last access times of their files are " +
  "used instead, if the file system records them. Tools that cache the result of a resolution " +
  "don't go through coursier when reusing it: pick a duration long enough that they resolve " +
  "again within it. Don't run it " +
  "while other processes use the cache."
)
final case class CachePruneOptions(
  @HelpMessage("Cache directory (defaults to environment variable COURSIER_CACHE, or ~/.cache/coursier/v1 on Linux and ~/Library/Caches/Coursier/v1 on Mac)")
    cache: Option[String] = None,
  @HelpMessage("Remove the directories that weren't used for longer than this (default: 30 days)")
  @ValueDescription("duration")
    olderThan: Option[String] = None,
  @HelpMessage("Only print what would be removed")
    dryRun: Boolean = false
) derives Parser, Help
// format: on
