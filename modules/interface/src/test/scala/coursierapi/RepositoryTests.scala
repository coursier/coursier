package coursierapi

import coursier.{LocalRepositories, Repositories}
import coursier.internal.api.ApiHelper
import scala.jdk.CollectionConverters._
import utest._

object RepositoryTests extends TestSuite {

  val tests = Tests {

    test("maven") {
      val initialRepo = MavenRepository.of("https://artifacts.corp.com")

      test("simple") {
        val repo  = initialRepo
        val repo0 = ApiHelper.repository(ApiHelper.repository(repo))
        assert(repo == repo0)
      }

      test("credentials") {
        val repo = MavenRepository.of(initialRepo)
          .withCredentials(Credentials.of("a", "1234"))
        val repo0 = ApiHelper.repository(ApiHelper.repository(repo))
        assert(repo != initialRepo)
        assert(repo == repo0)
      }

      test("releasesAndSnapshots") {
        val central = "https://repo1.maven.org/maven2"
        val repos = Seq(
          MavenRepository.of(initialRepo).withSnapshots(false),
          MavenRepository.of(initialRepo).withReleases(false),
          MavenRepository.of(central),
          MavenRepository.of(central).withReleases(false).withSnapshots(false)
        )
        for (repo <- repos) {
          val scalaRepo = ApiHelper.repository(repo) match {
            case m: coursier.maven.MavenRepository => m
            case other => sys.error(s"Expected a Maven repository, got $other")
          }
          assert((
            scalaRepo.releases,
            scalaRepo.snapshots
          ) == ((repo.getReleases, repo.getSnapshots)))
          assert(ApiHelper.repository(scalaRepo) == repo)
          assert(MavenRepository.of(repo) == repo)
        }
        assert(repos(0) != initialRepo)
        // the settings don't depend on the URL
        ApiHelper.repository(MavenRepository.of(central + "/")) match {
          case m: coursier.maven.MavenRepository => assert(m.releases && m.snapshots)
          case other => sys.error(s"Expected a Maven repository, got $other")
        }
        assert(Repository.central().getReleases)
        assert(!Repository.central().getSnapshots)
      }

      test("serialization") {
        def deserialize(bytes: Array[Byte]): MavenRepository = {
          val in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes))
          try in.readObject().asInstanceOf[MavenRepository]
          finally in.close()
        }
        def serialize(repo: MavenRepository): Array[Byte] = {
          val bytes = new java.io.ByteArrayOutputStream
          val out   = new java.io.ObjectOutputStream(bytes)
          try out.writeObject(repo)
          finally out.close()
          bytes.toByteArray
        }

        // MavenRepository.of("https://repo.example.com/maven2"), serialized by interface 1.0.30
        val serializedBefore = java.util.Base64.getDecoder.decode(
          "rO0ABXNyABtjb3Vyc2llcmFwaS5NYXZlblJlcG9zaXRvcnmBWBhes5u5mwIAAkwABGJhc2V0ABJMamF2YS9sYW5nL1N0cmluZztMAAtjcmVkZW50aWFsc3QAGUxjb3Vyc2llcmFwaS9DcmVkZW50aWFsczt4cHQAH2h0dHBzOi8vcmVwby5leGFtcGxlLmNvbS9tYXZlbjJw"
        )
        assert(
          deserialize(serializedBefore) == MavenRepository.of("https://repo.example.com/maven2")
        )

        val repos = Seq(
          MavenRepository.of("https://repo.example.com/maven2"),
          MavenRepository.of("https://repo.example.com/maven2").withSnapshots(false),
          MavenRepository.of("https://repo.example.com/maven2").withReleases(false)
        )
        for (repo <- repos)
          assert(deserialize(serialize(repo)) == repo)
      }

      test("ivy2Local") {
        val toFromIvy2Local = ApiHelper.repository(Repository.ivy2Local())
        val ivy2Local       = LocalRepositories.ivy2Local
        assert(ivy2Local == toFromIvy2Local)
      }

      test("central") {
        val toFromCentral = ApiHelper.repository(Repository.central())
        val central       = Repositories.central
        assert(central == toFromCentral)
      }
    }

    test("parser") {
      test("central") {
        val parsed   = ApiHelper.repository(RepositoryParser.repository("central"))
        val expected = coursier.parse.RepositoryParser.repository("central").toOption.get
        assert(parsed == expected)
      }

      test("releasesOrSnapshotsOnly") {
        for (input <- Seq("gcs", "gcs-eu", "gcs-asia", "central:maven-snapshots")) {
          val parsed   = ApiHelper.repository(RepositoryParser.repository(input))
          val expected = coursier.parse.RepositoryParser.repository(input).toOption.get
          assert(parsed == expected)
        }
      }

      test("releasesOrSnapshotsOnlyPrefixes") {
        val inputs = Seq(
          "releases-only:https://repo.example.com/maven2",
          "snapshots-only:https://repo.example.com/maven2",
          "releases-only:google"
        )
        for (input <- inputs) {
          val parsed   = ApiHelper.repository(RepositoryParser.repository(input))
          val expected = coursier.parse.RepositoryParser.repository(input).toOption.get
          assert(parsed == expected)
        }
        val releasesOnly = RepositoryParser.repository(inputs.head)
        assert(
          releasesOnly == MavenRepository.of("https://repo.example.com/maven2").withSnapshots(false)
        )
        val snapshotsOnly = RepositoryParser.repository(inputs(1))
        assert(
          snapshotsOnly == MavenRepository.of("https://repo.example.com/maven2").withReleases(false)
        )
        assertThrows[IllegalArgumentException] {
          RepositoryParser.repository("releases-only:ivy2Local")
        }
      }

      test("ivy2Local") {
        val parsed   = ApiHelper.repository(RepositoryParser.repository("ivy2Local"))
        val expected = coursier.parse.RepositoryParser.repository("ivy2Local").toOption.get
        assert(parsed == expected)
      }

      test("ivyPattern") {
        val input    = "ivy:https://repo/[organisation]/[module]/[revision]/[artifact].[ext]"
        val parsed   = ApiHelper.repository(RepositoryParser.repository(input))
        val expected = coursier.parse.RepositoryParser.repository(input).toOption.get
        assert(parsed == expected)
      }

      test("invalidSingle") {
        val input = "ivy:[unclosed"
        assertThrows[IllegalArgumentException] {
          RepositoryParser.repository(input)
        }
      }

      test("batch") {
        val inputs = List("central", "ivy2Local")
        val parsed = RepositoryParser.repositories(inputs.asJava).asScala.map(ApiHelper.repository)
        val expected = inputs.map(s => coursier.parse.RepositoryParser.repository(s).toOption.get)
        assert(parsed.toList == expected)
      }

      test("invalidBatch") {
        val ex = assertThrows[coursierapi.error.RepositoryParsingError] {
          RepositoryParser.repositories(List("ivy:[unclosed", "ivy:[alsoUnclosed").asJava)
        }
        assert(ex.getErrors.size() == 2)
      }
    }

  }

}
