package coursier.internal

import coursier.Repositories
import coursier.core.Repository
import coursier.ivy.IvyRepository
import coursier.maven.MavenRepository

object SharedRepositoryParser {

  private val releasesOnlyPrefix  = "releases-only:"
  private val snapshotsOnlyPrefix = "snapshots-only:"

  /** The releases-only: and snapshots-only: prefixes */
  val releasesOrSnapshotsOnlyPrefixes: Seq[String] = Seq(releasesOnlyPrefix, snapshotsOnlyPrefix)

  /** Handles the releases-only: and snapshots-only: prefixes
    *
    * The repository after such a prefix is parsed with `parse`, and must be a Maven repository. The
    * prefix sets both its releases and snapshots settings, whatever they were. Errors don't repeat
    * the input, which may contain credentials.
    */
  def withReleasesOrSnapshotsOnly(input: String)(
    parse: String => Either[String, Repository]
  ): Either[String, Repository] = {
    def only(prefix: String, releases: Boolean): Either[String, Repository] = {
      val inner = input.stripPrefix(prefix)
      if (inner.isEmpty)
        Left(s"Expected a repository after $prefix")
      else if (inner.startsWith(releasesOnlyPrefix) || inner.startsWith(snapshotsOnlyPrefix))
        Left(s"Only one $releasesOnlyPrefix or $snapshotsOnlyPrefix prefix is allowed")
      else
        parse(inner).flatMap {
          case m: MavenRepository =>
            Right(m.copy(releases = releases, snapshots = !releases))
          case _ =>
            Left("Only Maven repositories can be releases-only or snapshots-only")
        }
    }

    if (input.startsWith(releasesOnlyPrefix))
      only(releasesOnlyPrefix, releases = true)
    else if (input.startsWith(snapshotsOnlyPrefix))
      only(snapshotsOnlyPrefix, releases = false)
    else
      parse(input)
  }

  /** The releases-only: or snapshots-only: prefix giving a Maven repository these settings
    *
    * Empty if it hosts both, or neither, which no prefix gives.
    */
  def releasesOrSnapshotsOnlyPrefix(releases: Boolean, snapshots: Boolean): String =
    if (releases && !snapshots) releasesOnlyPrefix
    else if (snapshots && !releases) snapshotsOnlyPrefix
    else ""

  /** Splits a repository string into its releases-only: or snapshots-only: prefix, or "", and the
    * rest
    */
  def splitReleasesOrSnapshotsOnlyPrefix(input: String): (String, String) =
    releasesOrSnapshotsOnlyPrefixes.find(input.startsWith) match {
      case Some(prefix) => (prefix, input.stripPrefix(prefix))
      case None         => ("", input)
    }

  def repository(s: String): Either[String, Repository] =
    if (s == "central")
      Right(Repositories.central)
    else if (s.startsWith("central:"))
      Right(Repositories.centralRepository(s.stripPrefix("central:")))
    else if (s.startsWith("sonatype:"))
      Right(Repositories.sonatype(s.stripPrefix("sonatype:")))
    else if (s.startsWith("sonatype-s01:"))
      Right(Repositories.sonatypeS01(s.stripPrefix("sonatype-s01:")))
    else if (s.startsWith("bintray:")) {
      val s0 = s.stripPrefix("bintray:")
      val id =
        if (s.contains("/")) s0
        else s0 + "/maven"

      Right(Repositories.bintray(id))
    }
    else if (s.startsWith("bintray-ivy:"))
      Right(Repositories.bintrayIvy(s.stripPrefix("bintray-ivy:")))
    else if (s.startsWith("typesafe:ivy-"))
      Right(Repositories.typesafeIvy(s.stripPrefix("typesafe:ivy-")))
    else if (s.startsWith("typesafe:"))
      Right(Repositories.typesafe(s.stripPrefix("typesafe:")))
    else if (s.startsWith("sbt-maven:"))
      Right(Repositories.sbtMaven(s.stripPrefix("sbt-maven:")))
    else if (s.startsWith("sbt-plugin:"))
      Right(Repositories.sbtPlugin(s.stripPrefix("sbt-plugin:")))
    else if (s == "scala-integration" || s == "scala-nightlies")
      Right(Repositories.scalaIntegration)
    else if (s.startsWith("ivy:")) {
      val s0     = s.stripPrefix("ivy:")
      val sepIdx = s0.indexOf('|')
      if (sepIdx < 0)
        IvyRepository.parse(s0)
      else {
        val mainPart     = s0.substring(0, sepIdx)
        val metadataPart = s0.substring(sepIdx + 1)
        IvyRepository.parse(mainPart, Some(metadataPart))
      }
    }
    else if (s == "jitpack")
      Right(Repositories.jitpack)
    else if (s == "clojars")
      Right(Repositories.clojars)
    else if (s == "jcenter")
      Right(Repositories.jcenter)
    else if (s == "google")
      Right(Repositories.google)
    else if (s == "gcs")
      Right(Repositories.centralGcs)
    else if (s == "gcs-eu")
      Right(Repositories.centralGcsEu)
    else if (s == "gcs-asia")
      Right(Repositories.centralGcsAsia)
    else if (s.startsWith("apache:"))
      Right(Repositories.apache(s.stripPrefix("apache:")))
    else
      Right(MavenRepository(s))

}
