package coursier.credentials

/** Credentials for GitHub Packages Maven repositories, from a GitHub token
  *
  * GitHub Packages Maven repositories (`https://maven.pkg.github.com/…`) ask for credentials even
  * for public packages, and accept any GitHub token for these, whichever repository or organization
  * it was created for (including the `GITHUB_TOKEN` of GitHub Actions jobs, even without the
  * `packages` permission). GitHub ignores the user name.
  *
  * These credentials only apply to `https://maven.pkg.github.com`, and are tried after all the
  * other credentials, so that ones explicitly passed for that host take precedence.
  */
final class GitHubTokenCredentials(val token: Password[String]) extends Credentials {

  def get(): Seq[DirectCredentials] =
    Seq(
      DirectCredentials(
        host = GitHubTokenCredentials.origin,
        usernameOpt = Some(GitHubTokenCredentials.user),
        passwordOpt = Some(token)
      )
    )

  override def isFallback: Boolean = true

  override def equals(obj: Any): Boolean =
    obj match {
      case other: GitHubTokenCredentials => token == other.token
      case _                             => false
    }
  override def hashCode(): Int  = ("GitHubTokenCredentials", token).##
  override def toString: String = s"GitHubTokenCredentials($token)"
}

object GitHubTokenCredentials {

  /** The only origin these credentials are sent to */
  val origin = "https://maven.pkg.github.com"

  /** User name sent along the token, that GitHub ignores
    *
    * It ends up in the cache paths of the downloaded files, so it's better not to change it.
    */
  val user = "token"

  def apply(token: String): GitHubTokenCredentials =
    new GitHubTokenCredentials(Password(token))

  /** Environment variables a GitHub token is read from, in order */
  val envVars: Seq[String] = Seq("GITHUB_TOKEN", "GH_TOKEN")

  /** Credentials from the first non-empty value of `envVars` in `env`, if any */
  def fromEnv(env: String => Option[String]): Option[GitHubTokenCredentials] =
    envVars.iterator
      .flatMap(name => env(name).map(_.trim).filter(_.nonEmpty))
      .take(1)
      .toList
      .headOption
      .map(apply)
}
