package coursier.internal

import coursier.core.Repository
import coursier.{LocalRepositories, Repositories}

trait SharedRepositories {
  def central: Repository

  /** The default repositories, when no environment variable, Java property or configuration file
    * sets them
    *
    * When the `CI` environment variable is set, the Google Cloud Storage mirror of Maven Central
    * comes right before Maven Central itself, so that CI runs spare Maven Central (and its rate
    * limits). Anything missing from the mirror is still looked up on Maven Central.
    */
  def hardCodedDefaultRepositories: Seq[Repository] = {
    val ciRepositories =
      if (System.getenv("CI") == null) Nil
      else Seq(Repositories.centralGcs)
    Seq(LocalRepositories.ivy2Local) ++ ciRepositories ++ Seq(central)
  }
}
