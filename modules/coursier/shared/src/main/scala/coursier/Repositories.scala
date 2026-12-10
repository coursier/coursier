package coursier

import coursier.internal.SharedRepositories
import coursier.ivy.IvyRepository

object Repositories extends SharedRepositories {
  // Maven Central only hosts releases, and its snapshot repository only snapshots
  def central: MavenRepository =
    MavenRepository("https://repo1.maven.org/maven2").copy(snapshots = false)
  def centralMavenSnapshots: MavenRepository =
    MavenRepository("https://central.sonatype.com/repository/maven-snapshots")
      .copy(releases = false)
  def centralRepository(name: String): MavenRepository =
    if (name == "maven-snapshots") centralMavenSnapshots
    else MavenRepository(s"https://central.sonatype.com/repository/$name")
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
  // Mirrors of Maven Central, so they only host releases too
  def centralGcs: MavenRepository =
    MavenRepository("https://maven-central.storage-download.googleapis.com/maven2")
      .copy(snapshots = false)
  def centralGcsEu: MavenRepository =
    MavenRepository("https://maven-central-eu.storage-download.googleapis.com/maven2")
      .copy(snapshots = false)
  def centralGcsAsia: MavenRepository =
    MavenRepository("https://maven-central-asia.storage-download.googleapis.com/maven2")
      .copy(snapshots = false)

  def apache(id: String): MavenRepository =
    MavenRepository(s"https://repository.apache.org/content/repositories/$id")
}
