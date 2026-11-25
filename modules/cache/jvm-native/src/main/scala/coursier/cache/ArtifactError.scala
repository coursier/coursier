package coursier.cache

import coursier.util.Artifact

import java.io.File

import scala.concurrent.duration.FiniteDuration

sealed abstract class ArtifactError(
  val `type`: String,
  val message: String,
  parentOpt: Option[Throwable]
) extends Exception(s"${`type`}: $message", parentOpt.orNull) {

  def this(`type`: String, message: String) =
    this(`type`, message, None)

  def describe: String = getMessage

  final def notFound: Boolean = this match {
    case _: ArtifactError.NotFound => true
    case _                         => false
  }

  final def forbidden: Boolean = this match {
    case _: ArtifactError.Forbidden => true
    case _                          => false
  }
}

object ArtifactError {

  // format: off
  final class DownloadError(val reason: String, e: Option[Throwable]) extends ArtifactError(
    "download error",
    reason,
    e
  )
  // format: on

  /** A response the origin server did not produce itself
    *
    * Only ever returned when the cache is asked to reject them (`rejectNonAuthoritativeResponses`
    * on `FileCache`): a 203 is a valid response, and most of the time its body is the artifact,
    * merely transformed by a proxy on the way.
    *
    * It is worth failing on when a repository answers 203 in place of an authentication challenge -
    * Azure DevOps artifact feeds return a sign-in page that way - as the body then gets cached as
    * if it were the artifact.
    */
  // format: off
  final class NonAuthoritative(
    val url: String
  ) extends ArtifactError(
    "non-authoritative information",
    s"$url (HTTP 203)"
  )
  // format: on

  // format: off
  final class NotFound(
    val file: String,
    val permanent: Option[Boolean] = None,
    causeOpt: Option[Throwable] = None
  ) extends ArtifactError(
    "not found",
    file,
    causeOpt
  ) {
    // format: on

    def this(
      file: String,
      permanent: Option[Boolean]
    ) = this(file, permanent, None)
  }

  // format: off
  final class Forbidden(
    val file: String
  ) extends ArtifactError(
    "forbidden",
    file
  )
  // format: on

  // format: off
  final class Unauthorized(
    val file: String,
    val realm: Option[String]
  ) extends ArtifactError(
    "unauthorized",
    file + realm.fold("")(" (" + _ + ")")
  )
  // format: on

  // format: off
  @deprecated("Scheduled to be removed", "2.1.25")
  final class RetryableServerError(
    val url: String,
    val responseCode: Int
  ) extends ArtifactError(
    "retryable server error",
    s"$url (HTTP $responseCode)"
  )
  // format: on

  // format: off
  final class InternalServerError(
    val url: String,
    val responseCode: Int,
    val retryAfterOpt: Option[FiniteDuration]
  ) extends ArtifactError(
    "internal server error",
    s"$url (HTTP $responseCode)"
  ) {
    def this(
      url: String,
      responseCode: Int
    ) = this(url, responseCode, None)
  }
  // format: on

  // format: off
  /** The server answered with an HTTP 408: it gave up waiting for our request */
  final class RequestTimeout(
    val url: String,
    val retryAfterOpt: Option[FiniteDuration]
  ) extends ArtifactError(
    "request timeout",
    s"$url (HTTP 408)"
  )
  // format: on

  // format: off
  final class RetryableHttpError(
    val url: String,
    val responseCode: Int,
    val retryAfterOpt: Option[FiniteDuration],
    val userAgentOpt: Option[String]
  ) extends ArtifactError(
    "retryable HTTP error",
    // naming the pause matters when it is why we gave up: a Retry-After longer than
    // COURSIER_MAX_HTTP_RETRY_AFTER ends the download rather than being retried at that pace
    s"$url (HTTP $responseCode" + retryAfterOpt.fold("")(d => s", Retry-After: $d") +
      // rate limits are per client, and repositories tell clients apart by their User-Agent -
      // naming it tells users which one got throttled, and what to quote when asking the
      // repository about it (see https://central.sonatype.org/faq/429-tooling-provider/)
      userAgentOpt.fold("")(agent => ", User-Agent: \"" + agent + "\"") + ")"
  ) {
    def this(
      url: String,
      responseCode: Int,
      retryAfterOpt: Option[FiniteDuration]
    ) = this(url, responseCode, retryAfterOpt, None)
    def this(
      url: String,
      responseCode: Int
    ) = this(url, responseCode, None, None)
  }
  // format: on

  // format: off
  final class ChecksumNotFound(
    val sumType: String,
    val file: String
  ) extends ArtifactError(
    "checksum not found",
    file
  )
  // format: on

  // format: off
  final class ChecksumErrors(
    val errors: Seq[(String, String)]
  ) extends ArtifactError(
    "checksum errors",
    errors.map { case (k, v) => s"$k: $v" }.mkString(", ")
  )
  // format: on

  // format: off
  final class ChecksumFormatError(
    val sumType: String,
    val file: String
  ) extends ArtifactError(
    "checksum format error",
    file
  )
  // format: on

  // format: off
  final class WrongChecksum(
    val sumType: String,
    val got: String,
    val expected: String,
    val file: String,
    val sumFile: String
  ) extends ArtifactError(
    "wrong checksum",
    s"$file (expected $sumType $expected in $sumFile, got $got)"
  )
  // format: on

  /** The checksum of a file isn't the one it was expected to have
    *
    * Unlike [[WrongChecksum]], the expected checksum doesn't come from a checksum file, but was
    * passed by the caller (like `JvmCache`, that gets checksums from JVM indices).
    */
  // format: off
  final class UnexpectedChecksum(
    val sumType: String,
    val got: String,
    val expected: String,
    val file: String
  ) extends ArtifactError(
    "wrong checksum",
    s"$file (expected $sumType $expected, got $got)"
  )
  // format: on

  // format: off
  final class WrongLength(
    val got: Long,
    val expected: Long,
    val file: String
  ) extends ArtifactError(
    "wrong length",
    s"$file (expected $expected B, got $got B)"
  )
  // format: on

  // format: off
  final class FileTooOldOrNotFound(
    val file: String
  ) extends ArtifactError(
    "file in cache not found or too old",
    file
  )
  // format: on

  // format: off
  final class ForbiddenChangingArtifact(val url: String) extends ArtifactError(
    "changing artifact found",
    url
  )
  // format: on

  // format: off
  final class MissingOtherArtifactCheck(
    val mainArtifact: Artifact,
    val otherArtifact: Artifact
  ) extends ArtifactError(
    "missing check for other artifact",
    s"${otherArtifact.url} needs to be checked before trying to use ${mainArtifact.url}"
  )
  // format: on

  sealed abstract class Recoverable(
    `type`: String,
    message: String,
    parentOpt: Option[Throwable]
  ) extends ArtifactError(`type`, message, parentOpt) {
    def this(`type`: String, message: String) =
      this(`type`, message, None)
  }
  // format: off
  final class Locked(val file: File) extends Recoverable(
    "locked",
    file.toString
  )
  @deprecated("Not thrown by coursier anymore", "2.1.0-RC2")
  final class ConcurrentDownload(val url: String) extends Recoverable(
    "concurrent download",
    url
  )
  // format: on

  /** A file of the cache went away while its checksum was being checked
    *
    * Another thread or process removed or replaced it in the meantime, like when several of them
    * update the same changing artifact (the `maven-metadata.xml` of a snapshot, say) at the same
    * time, and one of them finds a stale copy, deletes it, and downloads it again. Getting the file
    * again is enough to recover from that.
    */
  // format: off
  final class ConcurrentlyModified(val file: String) extends Recoverable(
    "file modified concurrently",
    file
  )
  // format: on

}
