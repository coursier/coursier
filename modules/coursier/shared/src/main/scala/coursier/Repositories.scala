package coursier

import coursier.internal.SharedRepositories
import coursier.ivy.IvyRepository

object Repositories extends SharedRepositories {
  def central: MavenRepository =
    MavenRepository("https://repo1.maven.org/maven2")
  def centralMavenSnapshots: MavenRepository =
    centralRepository("maven-snapshots")
  def centralRepository(name: String): MavenRepository =
    MavenRepository(s"https://central.sonatype.com/repository/$name")
  def sonatype(name: String): MavenRepository =
    MavenRepository(s"https://oss.sonatype.org/content/repositories/$name")
  def sonatypeS01(name: String): MavenRepository =
    MavenRepository(s"https://s01.oss.sonatype.org/content/repositories/$name")
  def bintray(id: String): MavenRepository =
    MavenRepository(s"https://dl.bintray.com/$id")
  def bintray(owner: String, repo: String): MavenRepository =
    bintray(s"$owner/$repo")
  def bintrayIvy(id: String): IvyRepository =
    IvyRepository.fromPattern(
      s"https://dl.bintray.com/${id.stripSuffix("/")}/" +:
        coursier.ivy.Pattern.default
    )
  def typesafe(id: String): MavenRepository =
    MavenRepository(s"https://repo.typesafe.com/typesafe/$id")
  def typesafeIvy(id: String): IvyRepository =
    IvyRepository.fromPattern(
      s"https://repo.typesafe.com/typesafe/ivy-$id/" +:
        coursier.ivy.Pattern.default
    )
  def sbtPlugin(id: String): IvyRepository =
    IvyRepository.fromPattern(
      s"https://repo.scala-sbt.org/scalasbt/sbt-plugin-$id/" +:
        coursier.ivy.Pattern.default
    )
  def sbtMaven(id: String): MavenRepository =
    MavenRepository(s"https://repo.scala-sbt.org/scalasbt/maven-$id")
  def scalaIntegration: MavenRepository =
    MavenRepository("https://scala-ci.typesafe.com/artifactory/scala-integration")
  def jitpack: MavenRepository =
    MavenRepository("https://jitpack.io")
  def clojars: MavenRepository =
    MavenRepository("https://repo.clojars.org")
  def jcenter: MavenRepository =
    MavenRepository("https://jcenter.bintray.com")
  def google: MavenRepository =
    MavenRepository("https://maven.google.com")

  // https://storage-download.googleapis.com/maven-central/index.html
  def centralGcs: MavenRepository =
    MavenRepository("https://maven-central.storage-download.googleapis.com/maven2")
  def centralGcsEu: MavenRepository =
    MavenRepository("https://maven-central-eu.storage-download.googleapis.com/maven2")
  def centralGcsAsia: MavenRepository =
    MavenRepository("https://maven-central-asia.storage-download.googleapis.com/maven2")

  /** A GitHub Packages Maven repository, `https://maven.pkg.github.com/$owner/$repo`
    *
    * Downloading from it requires credentials, even for public packages: any GitHub token works for
    * public ones, passed like other credentials for `maven.pkg.github.com`. The repository part of
    * the URL is required, but doesn't restrict what can be read: all the packages of `owner` are
    * available from any of its repositories.
    */
  def github(owner: String, repo: String): MavenRepository =
    MavenRepository(s"https://maven.pkg.github.com/$owner/$repo")

  /** A GitHub Packages Maven repository, from an `owner/repo` string, see `github(owner, repo)` */
  def github(id: String): MavenRepository =
    MavenRepository(s"https://maven.pkg.github.com/${id.stripSuffix("/")}")

  def apache(id: String): MavenRepository =
    MavenRepository(s"https://repository.apache.org/content/repositories/$id")
}
