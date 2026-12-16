package coursier.tests

import coursier.Repositories
import coursier.core.{Module, ModuleName, Organization, Repository}
import coursier.maven.{MavenRepository, SbtMavenRepository}
import coursier.params.MavenMirror
import utest._

object MavenMirrorTests extends TestSuite {

  private val sbtPluginModule = Module(
    Organization("com.typesafe"),
    ModuleName("sbt-mima-plugin"),
    Map(
      "scalaVersion" -> "2.12",
      "sbtVersion"   -> "1.0"
    )
  )

  val tests = Tests {
    test("trailingSlashInMirrorToUrlIsNormalized") {
      val mirror = MavenMirror(Seq("*"), "https://proxy.example.com/")
      val replaced = mirror.matches(MavenRepository("https://repo1.maven.org/maven2")) match {
        case Some(r: MavenRepository) => r
        case other =>
          sys.error(s"Expected Some(MavenRepository instance), got $other")
      }
      assert(replaced.root == "https://proxy.example.com")
      val testUrl = replaced.urlFor(Seq("com", "typesafe", "sbt-mima-plugin"))
      assert(testUrl == "https://proxy.example.com/com/typesafe/sbt-mima-plugin")
    }

    test("preservesSbtMavenRepositoryAfterMirroring") {
      val mirror  = MavenMirror(Seq("*"), "https://proxy.example.com/")
      val sbtRepo = SbtMavenRepository("https://repo1.maven.org/maven2")

      val replaced = mirror.matches(sbtRepo) match {
        case Some(r: SbtMavenRepository) => r
        case other =>
          sys.error(s"Expected Some(SbtMavenRepository instance), got $other")
      }
      val moduleDir = replaced.moduleDirectory(sbtPluginModule)

      assert(replaced.isInstanceOf[SbtMavenRepository])
      assert(replaced.root == "https://proxy.example.com")
      assert(moduleDir == "sbt-mima-plugin_2.12_1.0")
      val testUrl =
        replaced.urlFor(Seq("com", "typesafe", moduleDir, "1.1.4", s"$moduleDir-1.1.4.pom"))
      assert(
        testUrl == "https://proxy.example.com/com/typesafe/sbt-mima-plugin_2.12_1.0/1.1.4/sbt-mima-plugin_2.12_1.0-1.1.4.pom"
      )
    }

    test("keepsReleasesAndSnapshots") {
      val mirror = MavenMirror(Seq("*"), "https://proxy.example.com/")
      def hosts(repo: Repository): (Boolean, Boolean) =
        mirror.matches(repo) match {
          case Some(m: MavenRepository) =>
            assert(m.root == "https://proxy.example.com")
            (m.releases, m.snapshots)
          case Some(m: SbtMavenRepository) =>
            assert(m.root == "https://proxy.example.com")
            (m.releases, m.snapshots)
          case other =>
            sys.error(s"Expected a Maven repository, got $other")
        }
      assert(hosts(Repositories.central) == ((true, false)))
      assert(hosts(Repositories.centralMavenSnapshots) == ((false, true)))
      assert(hosts(SbtMavenRepository(Repositories.central)) == ((true, false)))
    }
  }
}
