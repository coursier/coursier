package coursier.params

import coursier.core.Repository
import coursier.maven.MavenRepositoryLike

import scala.collection.compat._

abstract class Mirror extends Serializable {
  def matches(repo: Repository): Option[Repository]

  /** Repositories replacing `repo`, tried in order, if this mirror matches it
    *
    * Defaults to the repository returned by [[matches]]. Mirrors keeping the original repository as
    * a fallback, like [[MavenMirrorWithFallback]], return several repositories.
    */
  def replacements(repo: Repository): Option[Seq[Repository]] =
    matches(repo).map(Seq(_))
}

object Mirror {
  def replace(repositories: Seq[Repository], mirrors: Seq[Mirror]): Seq[Repository] = {
    // each repository, along with whether a mirror added it next to the one it replaces
    val replaced = repositories.flatMap { repo =>
      val it = mirrors
        .iterator
        .flatMap(_.replacements(repo).iterator)
      if (it.hasNext)
        it.next() match {
          case Seq(single) => Seq((single, false))
          case several     => several.map(r => (r, r != repo))
        }
      else
        Seq((repo, false))
    }
    // Added repositories are skipped if the other resulting repositories have a Maven repository
    // with the same root, and the same credentials if they have some, like a mirror that is also
    // listed explicitly
    lazy val others = replaced.collect { case (m: MavenRepositoryLike, false) => m }
    def isListed(repo: Repository): Boolean =
      repo match {
        case m: MavenRepositoryLike =>
          others.exists { other =>
            other.root == m.root &&
            (m.authentication.isEmpty || other.authentication == m.authentication)
          }
        case _ => false
      }
    replaced
      .collect {
        case (r, added) if !added || !isListed(r) => r
      }
      .distinct
  }

  private def parseMirrorString(input: String): Either[String, (String, Seq[String])] =
    input.split("=", 2) match {
      case Array(dest, froms) =>
        Right((
          dest.trim,
          immutable.ArraySeq.unsafeWrapArray(froms.split(";")).map(_.trim).filter(_.nonEmpty)
        ))
      case _ =>
        Left(s"Invalid mirror definition '$input', expected 'dest=source1;source2;...'")
    }

  def parse(input: String): Either[String, Mirror] =
    if (input.startsWith("tree:"))
      parseMirrorString(input.stripPrefix("tree:")).map {
        case (dest, froms) =>
          TreeMirror(froms, dest)
      }
    else if (input.startsWith("maven:"))
      parseMirrorString(input.stripPrefix("maven:")).map {
        case (dest, froms) =>
          MavenMirror(froms, dest)
      }
    else
      parseMirrorString(input).map {
        case (dest, froms) =>
          MavenMirror(froms, dest)
      }
}
