package coursier.params

import coursier.core.{Authentication, Repository}
import coursier.maven.MavenRepositoryLike

import dataclass.data

/** Like [[MavenMirror]], but keeps the mirrored repositories after the mirror, as fallbacks
  *
  * [[Mirror.replace]] replaces each matched repository by the mirror, followed by the repository
  * itself. Resolution then looks for module metadata in the mirror first, and in the original
  * repository if the mirror doesn't have it, like when a mirror lags behind. Artifacts are
  * downloaded from the repository the module metadata came from, with no fallback.
  *
  * [[matches]] returns the mirror only, like [[MavenMirror]] does. Use [[replacements]] to get the
  * fallback too.
  *
  * @param authentication
  *   credentials to pass to the mirror
  */
@data(setters = false) case class MavenMirrorWithFallback(
  from: Seq[String],
  to: String,
  authentication: Option[Authentication] = None
) extends Mirror {

  private val mirror = MavenMirror(from, to)

  def matches(repo: Repository): Option[Repository] =
    mirror.matches(repo).map {
      case m: MavenRepositoryLike => m.withAuthentication(authentication)
      case other                  => other
    }

  override def replacements(repo: Repository): Option[Seq[Repository]] =
    matches(repo).map(Seq(_, repo))
}
