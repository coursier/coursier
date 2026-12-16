package coursier.maven

import coursier.core.{
  Dependency,
  Module,
  ModuleName,
  Organization,
  Project,
  Repository,
  Resolution,
  ResolutionProcess,
  Versions
}
import coursier.util.{EitherT, Gather}
import coursier.version.{Version, VersionConstraint}
import utest._

import scala.collection.mutable

object ReleasesSnapshotsTests extends TestSuite {

  private type Id[A] = A
  private implicit val idGather: Gather[Id] =
    new Gather[Id] {
      def point[A](a: A): A                 = a
      def bind[A, B](elem: A)(f: A => B): B = f(elem)
      def gather[A](elems: Seq[A]): Seq[A]  = elems
    }

  private val module = Module(Organization("org.example"), ModuleName("lib"), Map.empty)

  private val root        = "https://repo.example.com/maven2"
  private val otherRoot   = "https://snapshots.example.com/maven2"
  private val timestamped = "1.0-20240101.123456-1"

  private def pom(version: String): String =
    s"""<project>
       |  <modelVersion>4.0.0</modelVersion>
       |  <groupId>org.example</groupId>
       |  <artifactId>lib</artifactId>
       |  <version>$version</version>
       |</project>
       |""".stripMargin

  private def versionListing(latest: String, release: String, versions: String*): String =
    s"""<metadata>
       |  <groupId>org.example</groupId>
       |  <artifactId>lib</artifactId>
       |  <versioning>
       |    <latest>$latest</latest>
       |    <release>$release</release>
       |    <versions>
       |${versions.map(v => s"      <version>$v</version>").mkString("\n")}
       |    </versions>
       |    <lastUpdated>20240101123456</lastUpdated>
       |  </versioning>
       |</metadata>
       |""".stripMargin

  private def snapshotFiles(root: String, baseVersion: String, timestamped: String) = {
    val dir = s"$root/org/example/lib/$baseVersion"
    Map(
      s"$dir/maven-metadata.xml" ->
        s"""<metadata>
           |  <groupId>org.example</groupId>
           |  <artifactId>lib</artifactId>
           |  <version>$baseVersion</version>
           |  <versioning>
           |    <snapshot>
           |      <timestamp>${timestamped.split('-').takeRight(2).head}</timestamp>
           |      <buildNumber>${timestamped.split('-').last}</buildNumber>
           |    </snapshot>
           |    <lastUpdated>20240101123456</lastUpdated>
           |    <snapshotVersions>
           |      <snapshotVersion>
           |        <extension>jar</extension>
           |        <value>$timestamped</value>
           |        <updated>20240101123456</updated>
           |      </snapshotVersion>
           |      <snapshotVersion>
           |        <extension>pom</extension>
           |        <value>$timestamped</value>
           |        <updated>20240101123456</updated>
           |      </snapshotVersion>
           |    </snapshotVersions>
           |  </versioning>
           |</metadata>
           |""".stripMargin,
      s"$dir/lib-$timestamped.pom" -> pom(baseVersion)
    )
  }

  /** Both kinds of versions of org.example:lib on `root` */
  private val files =
    snapshotFiles(root, "1.0-SNAPSHOT", timestamped) ++ Map(
      s"$root/org/example/lib/1.0/lib-1.0.pom" -> pom("1.0"),
      s"$root/org/example/lib/maven-metadata.xml" ->
        versionListing("1.0-SNAPSHOT", "1.0", "0.9", "1.0", "1.0-SNAPSHOT")
    )

  /** A fetch serving `files`, along with the URLs it gets asked for */
  private def recordingFetch(
    files: Map[String, String]
  ): (Repository.Fetch[Id], mutable.ListBuffer[String]) = {
    val requested = mutable.ListBuffer.empty[String]
    val fetch: Repository.Fetch[Id] = { artifact =>
      requested += artifact.url
      EitherT[Id, String, String](files.get(artifact.url).toRight(s"not found: ${artifact.url}"))
    }
    (fetch, requested)
  }

  /** Looks up org.example:lib on a repository, and returns the result and the requested URLs */
  private def find(repo: Repository, version: String): (Either[String, Project], Seq[String]) = {
    val (fetch, requested) = recordingFetch(files)
    val res                = repo.find0(module, Version(version), fetch).run.map(_._2)
    (res, requested.toList)
  }

  private def fetchVersions(
    repo: Repository,
    files: Map[String, String]
  ): Either[String, Versions] = {
    val (fetch, _) = recordingFetch(files)
    repo.versions(module, fetch).run.map(_._1)
  }

  /** Resolves org.example:lib, and returns the resolution and the requested URLs */
  private def resolve(
    repositories: Seq[Repository],
    version: String,
    files: Map[String, String]
  ): (Resolution, Seq[String]) = {
    val (fetch, requested) = recordingFetch(files)
    val res = ResolutionProcess(
      Resolution().copy(rootDependencies = Seq(Dependency(module, VersionConstraint(version))))
    ).run0[Id](ResolutionProcess.fetch0[Id](repositories, fetch))
    (res, requested.toList)
  }

  private def resolvedFrom(res: Resolution): Seq[(Repository, String)] =
    res.projectCache0.values.toSeq.map {
      case (source, proj) =>
        (source.asInstanceOf[Repository], proj.version0.asString)
    }

  private val kinds = Seq[(String, Boolean, Boolean) => MavenRepositoryLike.WithModuleSupport](
    (root, releases, snapshots) =>
      MavenRepository(root).copy(releases = releases, snapshots = snapshots),
    (root, releases, snapshots) =>
      SbtMavenRepository(root).copy(releases = releases, snapshots = snapshots)
  )

  private val snapshotVersions = Seq("1.0-SNAPSHOT", timestamped)

  val tests = Tests {

    test("lookUps") {
      for {
        kind      <- kinds
        releases  <- Seq(true, false)
        snapshots <- Seq(true, false)
        version   <- "1.0" +: snapshotVersions
      } {
        val isSnapshot       = version != "1.0"
        val hosted           = if (isSnapshot) snapshots else releases
        val (res, requested) = find(kind(root, releases, snapshots), version)
        if (hosted) {
          assert(res.isRight)
          assert(requested.nonEmpty)
        }
        else {
          val kindName = if (isSnapshot) "snapshots" else "releases"
          assert(res == Left(s"$root doesn't host $kindName"))
          assert(requested.isEmpty)
        }
      }
    }

    test("versionListings") {
      def listed(releases: Boolean, snapshots: Boolean) =
        kinds.map(kind => fetchVersions(kind(root, releases, snapshots), files)).distinct

      val all = Versions(
        Version("1.0-SNAPSHOT"),
        Version("1.0"),
        List("0.9", "1.0", "1.0-SNAPSHOT").map(Version(_)),
        None
      )
      assert(listed(
        releases = true,
        snapshots = true
      ).map(_.map(_.copy(lastUpdated = None))) == Seq(Right(all)))

      val releasesOnly = listed(releases = true, snapshots = false)
      assert(releasesOnly.map(_.map(_.copy(lastUpdated = None))) == Seq(Right(Versions(
        Version("1.0"),
        Version("1.0"),
        List("0.9", "1.0").map(Version(_)),
        None
      ))))

      val snapshotsOnly = listed(releases = false, snapshots = true)
      assert(snapshotsOnly.map(_.map(_.copy(lastUpdated = None))) == Seq(Right(Versions(
        Version("1.0-SNAPSHOT"),
        Version(""),
        List(Version("1.0-SNAPSHOT")),
        None
      ))))

      val nothing = listed(releases = false, snapshots = false)
      assert(nothing.forall(_.isLeft))
    }

    test("snapshotsResolvedFromNextRepository") {
      val files0 = snapshotFiles(otherRoot, "1.0-SNAPSHOT", timestamped)
      for {
        kind        <- kinds
        checkModule <- Seq(false, true)
        version     <- snapshotVersions
      } {
        val repositories = Seq(
          kind(root, true, false).withCheckModule(checkModule),
          kind(otherRoot, true, true).withCheckModule(checkModule)
        )
        val (res, requested) = resolve(repositories, version, files0)
        assert(res.errors0.isEmpty)
        assert(resolvedFrom(res).map(_._1) == Seq(repositories.last))
        assert(requested.nonEmpty)
        assert(requested.forall(_.startsWith(otherRoot)))
      }
    }

    test("latestIntegrationIgnoresVersionsNotHosted") {
      // root lists a snapshot newer than the one otherRoot has, but only hosts releases
      val files0 =
        snapshotFiles(otherRoot, "1.5-SNAPSHOT", "1.5-20240101.123456-1") ++ Map(
          s"$root/org/example/lib/maven-metadata.xml" ->
            versionListing("2.0-SNAPSHOT", "1.0", "1.0", "2.0-SNAPSHOT"),
          s"$root/org/example/lib/1.0/lib-1.0.pom" -> pom("1.0"),
          s"$otherRoot/org/example/lib/maven-metadata.xml" ->
            versionListing("1.5-SNAPSHOT", "", "1.5-SNAPSHOT")
        )
      for (kind <- kinds) {
        val repositories = Seq(kind(root, true, false), kind(otherRoot, true, true))
        val (res, _)     = resolve(repositories, "latest.integration", files0)
        assert(res.errors0.isEmpty)
        assert(resolvedFrom(res) == Seq((repositories.last, "1.5-SNAPSHOT")))
      }
    }

    test("noRequestsWhenHostingNothing") {
      for (kind <- kinds; checkHasModule <- Seq(false, true)) {
        val repo               = kind(root, false, false)
        val (fetch, requested) = recordingFetch(files)
        val res                = repo.versions(module, fetch, checkHasModule).run
        assert(res.isLeft)
        assert(requested.isEmpty)
      }
    }

    test("rangeFromDirectoryListing") {
      // no maven-metadata.xml, so the versions come from the directory listing
      val files0 = Map(
        s"$root/org/example/lib/" ->
          """<html><body><a href="1.0-RC1/">1.0-RC1/</a><a href="2.0-SNAPSHOT/">2.0-SNAPSHOT/</a></body></html>""",
        s"$root/org/example/lib/1.0-RC1/lib-1.0-RC1.pom" -> pom("1.0-RC1")
      )
      // SbtMavenRepository only lists directories for sbt plugins
      val repo             = MavenRepository(root).copy(snapshots = false)
      val (res, requested) = resolve(Seq(repo), "(,3.0)", files0)
      val errors           = res.errors0
      assert(errors.isEmpty)
      assert(resolvedFrom(res) == Seq((repo, "1.0-RC1")))
      assert(!requested.exists(_.stripPrefix("https://").contains("//")))
    }

    test("releaseHintsAreHostedReleases") {
      val releaseFiles = Map(
        s"$otherRoot/org/example/lib/maven-metadata.xml" -> versionListing("0.9", "0.9", "0.9"),
        s"$otherRoot/org/example/lib/0.9/lib-0.9.pom"    -> pom("0.9")
      )
      // listings of a snapshots-only repository that name a snapshot as release
      val cases = Seq[(String, Map[String, String], Boolean)](
        (
          "directory listing",
          Map(s"$root/org/example/lib/" ->
            """<html><body><a href="1.0-SNAPSHOT/">1.0-SNAPSHOT/</a></body></html>"""),
          // SbtMavenRepository only lists directories for sbt plugins
          false
        ),
        (
          "snapshot release",
          Map(s"$root/org/example/lib/maven-metadata.xml" ->
            versionListing("1.0-SNAPSHOT", "1.0-SNAPSHOT", "1.0-SNAPSHOT")),
          true
        ),
        (
          "timestamped release",
          Map(s"$root/org/example/lib/maven-metadata.xml" ->
            versionListing("1.0-SNAPSHOT", timestamped, "1.0-SNAPSHOT")),
          true
        ),
        (
          "timestamped latest",
          // a valid timestamped snapshot, listed as latest and available version
          Map(s"$root/org/example/lib/maven-metadata.xml" ->
            versionListing(timestamped, "", timestamped)) ++
            snapshotFiles(root, "1.0-SNAPSHOT", timestamped),
          true
        )
      )
      for {
        (name, files0, sbtToo) <- cases
        kind                   <- if (sbtToo) kinds else kinds.take(1)
      } {
        val snapshotsOnly = kind(root, false, true)
        val listed        = fetchVersions(snapshotsOnly, files0).map(_.release0.repr)
        assert(name.nonEmpty && listed == Right(""))

        val releases = kind(otherRoot, true, true)
        val (res, _) =
          resolve(Seq(snapshotsOnly, releases), "latest.release", files0 ++ releaseFiles)
        val errors = res.errors0
        assert(name.nonEmpty && errors.isEmpty)
        assert(name.nonEmpty && resolvedFrom(res) == Seq((releases, "0.9")))
      }

      // a releases-only repository falls back to its latest release
      for (kind <- kinds) {
        val listing = Map(s"$root/org/example/lib/maven-metadata.xml" ->
          versionListing("2.0-SNAPSHOT", "2.0-SNAPSHOT", "1.0", "2.0-SNAPSHOT"))
        val listed = fetchVersions(kind(root, true, false), listing)
          .map(v => (v.latest0.repr, v.release0.repr))
        assert(listed == Right(("1.0", "1.0")))
      }
    }

    test("conversionsKeepSettings") {
      val repo    = MavenRepository(root).copy(releases = false, snapshots = true)
      val sbtRepo = SbtMavenRepository(repo)
      assert(!sbtRepo.releases)
      assert(sbtRepo.snapshots)
      val copies = Seq[MavenRepositoryLike.WithModuleSupport](
        repo.withCheckModule(true),
        repo.copy(root = otherRoot, authentication = None),
        sbtRepo.withCheckModule(true),
        sbtRepo.copy(root = otherRoot, authentication = None)
      )
      for (copy <- copies) {
        val (res, requested) = find(copy, "1.0")
        assert(res.isLeft)
        assert(requested.isEmpty)
      }
    }

    test("defaultsHostBoth") {
      val repositories = Seq[MavenRepositoryLike.WithModuleSupport](
        MavenRepository(root),
        MavenRepository(root, None),
        MavenRepository(root, None, None, true, false),
        new MavenRepository(root, None, None, true, false),
        SbtMavenRepository(root),
        SbtMavenRepository(root, None),
        SbtMavenRepository(root, None, None, true),
        SbtMavenRepository(root, None, None, true, false),
        SbtMavenRepository(MavenRepository(root))
      )
      for (repo <- repositories; version <- "1.0" +: snapshotVersions) {
        val (res, requested) = find(repo, version)
        assert(res.isRight)
        assert(requested.nonEmpty)
      }
    }
  }
}
