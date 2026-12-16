package coursier.maven

import coursier.core.{
  Dependency,
  Module,
  ModuleName,
  Organization,
  Project,
  Repository,
  Resolution,
  ResolutionProcess
}
import coursier.util.{EitherT, Gather}
import coursier.version.{Version, VersionConstraint}
import utest._

import scala.collection.mutable

object ReleasesOnlyRepositoriesTests extends TestSuite {

  private type Id[A] = A
  private implicit val idGather: Gather[Id] =
    new Gather[Id] {
      def point[A](a: A): A                 = a
      def bind[A, B](elem: A)(f: A => B): B = f(elem)
      def gather[A](elems: Seq[A]): Seq[A]  = elems
    }

  private val module = Module(Organization("org.example"), ModuleName("lib"), Map.empty)

  private val snapshotRoot = "https://snapshots.example.com/maven2"
  private val timestamped  = "1.0-20240101.123456-1"

  /** A snapshot repository with a timestamped snapshot of org.example:lib:1.0-SNAPSHOT */
  private val snapshotFiles = {
    val dir = s"$snapshotRoot/org/example/lib/1.0-SNAPSHOT"
    Map(
      s"$dir/maven-metadata.xml" ->
        s"""<metadata>
           |  <groupId>org.example</groupId>
           |  <artifactId>lib</artifactId>
           |  <version>1.0-SNAPSHOT</version>
           |  <versioning>
           |    <snapshot>
           |      <timestamp>20240101.123456</timestamp>
           |      <buildNumber>1</buildNumber>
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
      s"$dir/lib-$timestamped.pom" ->
        """<project>
          |  <modelVersion>4.0.0</modelVersion>
          |  <groupId>org.example</groupId>
          |  <artifactId>lib</artifactId>
          |  <version>1.0-SNAPSHOT</version>
          |</project>
          |""".stripMargin
    )
  }

  /** A fetch serving `snapshotFiles`, along with the URLs it gets asked for */
  private def recordingFetch(): (Repository.Fetch[Id], mutable.ListBuffer[String]) = {
    val requested = mutable.ListBuffer.empty[String]
    val fetch: Repository.Fetch[Id] = { artifact =>
      requested += artifact.url
      EitherT[Id, String, String](
        snapshotFiles.get(artifact.url).toRight(s"not found: ${artifact.url}")
      )
    }
    (fetch, requested)
  }

  /** Looks up org.example:lib on a repository, and returns the result and the requested URLs */
  private def find(repo: Repository, version: String): (Either[String, Project], Seq[String]) = {
    val (fetch, requested) = recordingFetch()
    val res                = repo.find0(module, Version(version), fetch).run.map(_._2)
    (res, requested.toList)
  }

  /** Resolves org.example:lib, and returns the resolution and the requested URLs */
  private def resolve(
    repositories: Seq[Repository],
    version: String
  ): (Resolution, Seq[String]) = {
    val (fetch, requested) = recordingFetch()
    val res = ResolutionProcess(
      Resolution().copy(rootDependencies = Seq(Dependency(module, VersionConstraint(version))))
    ).run0[Id](ResolutionProcess.fetch0[Id](repositories, fetch))
    (res, requested.toList)
  }

  private val releasesOnlyRoots = Seq(
    "https://repo1.maven.org/maven2",
    "https://repo.maven.apache.org/maven2",
    "http://repo1.maven.org/maven2",
    "https://repo1.maven.org/maven2/",
    "https://REPO1.maven.org/maven2",
    "HTTPS://Repo1.Maven.Org/maven2",
    "https://repo1.maven.org:443/maven2",
    "http://repo1.maven.org:80/maven2",
    "https://maven-central.storage-download.googleapis.com/maven2",
    "https://maven-central-eu.storage-download.googleapis.com/maven2",
    "https://maven-central-asia.storage-download.googleapis.com/maven2"
  )

  private val snapshots = Seq("1.0-SNAPSHOT", timestamped)

  val tests = Tests {

    test("snapshotsNotLookedUp") {
      for (root <- releasesOnlyRoots; version <- snapshots) {
        val (res, requested) = find(MavenRepository(root), version)
        assert(res == Left(s"${root.stripSuffix("/")} doesn't host snapshots"))
        assert(requested.isEmpty)
      }
    }

    test("snapshotsNotLookedUpBySbtRepositories") {
      for (version <- snapshots) {
        val (res, requested) = find(SbtMavenRepository("https://repo1.maven.org/maven2"), version)
        assert(res.isLeft)
        assert(requested.isEmpty)
      }
    }

    test("snapshotsResolvedFromNextRepository") {
      val roots = Seq(
        "https://repo1.maven.org/maven2",
        "https://maven-central.storage-download.googleapis.com/maven2",
        snapshotRoot
      )
      val kinds = Seq[String => MavenRepositoryLike.WithModuleSupport](
        MavenRepository(_),
        SbtMavenRepository(_)
      )
      for {
        kind        <- kinds
        checkModule <- Seq(false, true)
        version     <- snapshots
      } {
        val repositories     = roots.map(kind(_).withCheckModule(checkModule))
        val (res, requested) = resolve(repositories, version)
        assert(res.errors0.isEmpty)
        val sources = res.projectCache0.values.toSeq.map {
          case (source, proj) => (source, proj.module)
        }
        assert(sources == Seq((repositories.last, module)))
        assert(requested.nonEmpty)
        assert(requested.forall(_.startsWith(snapshotRoot)))
      }
    }

    test("releasesLookedUp") {
      for (root <- releasesOnlyRoots) {
        val (_, requested) = find(MavenRepository(root), "1.0")
        assert(requested.exists(_.endsWith("/org/example/lib/1.0/lib-1.0.pom")))
      }
    }

    test("otherRepositoriesAskedForSnapshots") {
      val roots = Seq(
        "https://repo.example.com/maven2",
        // a proxy of Maven Central, which may also host snapshots
        "https://nexus.example.com/repository/maven-public",
        "https://repo1.maven.org/maven2-snapshots",
        // paths are case-sensitive
        "https://repo1.maven.org/MAVEN2",
        "https://repo1.maven.org:8443/maven2"
      )
      for (root <- roots) {
        val (_, requested) = find(MavenRepository(root), "1.0-SNAPSHOT")
        assert(requested.exists(_.endsWith("/1.0-SNAPSHOT/lib-1.0-SNAPSHOT.pom")))
        assert(requested.exists(_.endsWith("/1.0-SNAPSHOT/maven-metadata.xml")))
      }
    }
  }
}
