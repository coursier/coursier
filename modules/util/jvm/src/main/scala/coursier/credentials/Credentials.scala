package coursier.credentials

import java.io.File

abstract class Credentials extends Serializable {
  // calling this may incur I/O
  def get(): Seq[DirectCredentials]

  /** Whether these credentials are only tried after all the non-fallback ones
    *
    * Used for credentials that coursier picks by itself from the environment, like
    * [[GitHubTokenCredentials]], so that ones explicitly passed take precedence.
    */
  def isFallback: Boolean = false
}

object Credentials {

  def apply(): DirectCredentials = DirectCredentials()
  def apply(host: String, username: String, password: String): DirectCredentials =
    DirectCredentials(host, username, password)
  def apply(
    host: String,
    username: String,
    password: String,
    realm: Option[String]
  ): DirectCredentials = DirectCredentials(host, username, password, realm)
  def apply(host: String, username: String, password: String, realm: String): DirectCredentials =
    DirectCredentials(host, username, password, Option(realm))
  def apply(
    host: String,
    username: String,
    password: String,
    realm: Option[String],
    optional: Boolean
  ): DirectCredentials =
    DirectCredentials(host, Some(username), Some(Password(password)), realm, optional)
  def apply(
    host: String,
    username: String,
    password: String,
    realm: String,
    optional: Boolean
  ): DirectCredentials =
    DirectCredentials(host, Some(username), Some(Password(password)), Option(realm), optional)

  def apply(f: File): FileCredentials =
    FileCredentials(f.getAbsolutePath)
  def apply(f: File, optional: Boolean): FileCredentials =
    FileCredentials(f.getAbsolutePath, optional)
}
