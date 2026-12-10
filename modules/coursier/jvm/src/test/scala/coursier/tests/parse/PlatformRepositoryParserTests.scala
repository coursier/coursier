package coursier.tests.parse

import coursier.{LocalRepositories, Repositories}
import coursier.maven.MavenRepository
import coursier.parse._
import utest._
import coursier.core.Authentication

object PlatformRepositoryParserTests extends TestSuite {

  val tests = Tests {
    test("m2Local") {
      test {
        val res         = RepositoryParser.repository("m2Local")
        val expectedRes = Right(LocalRepositories.Dangerous.maven2Local)
        assert(res == expectedRes)
      }

      test {
        val res         = RepositoryParser.repository("m2local")
        val expectedRes = Right(LocalRepositories.Dangerous.maven2Local)
        assert(res == expectedRes)
      }
    }

    test("Maven Central") {
      // Unlike "central", a URL isn't assumed to only host releases
      val res         = RepositoryParser.repository("https://repo1.maven.org/maven2")
      val expectedRes = Right(Repositories.central.copy(snapshots = true))
      assert(res == expectedRes)
    }

    test("AWS codeartifact with password") {
      val res = RepositoryParser.repository(
        "https://aws:pass@domain.d.codeartifact.us-east-1.amazonaws.com/maven/dir"
      )
      val expectedRes = Right(MavenRepository(
        "https://domain.d.codeartifact.us-east-1.amazonaws.com/maven/dir"
      ).copy(authentication = Some(Authentication("aws", "pass"))))
      assert(res == expectedRes)
    }

    test("AWS codeartifact without password") {
      val res = RepositoryParser.repository(
        "https://aws@domain.d.codeartifact.us-east-1.amazonaws.com/maven/dir"
      )
      val expectedRes = Right(MavenRepository(
        "https://domain.d.codeartifact.us-east-1.amazonaws.com/maven/dir"
      ).copy(authentication = Some(Authentication("aws"))))
      assert(res == expectedRes)
    }

    test("releases-only: and snapshots-only:") {
      test("Maven Central") {
        val res = RepositoryParser.repository("releases-only:https://repo1.maven.org/maven2")
        assert(res == Right(Repositories.central))
      }

      test("m2Local") {
        val maven2Local = LocalRepositories.Dangerous.maven2Local
        assert(
          RepositoryParser.repository("releases-only:m2Local") ==
            Right(maven2Local.copy(snapshots = false))
        )
        assert(
          RepositoryParser.repository("snapshots-only:m2local") ==
            Right(maven2Local.copy(releases = false))
        )
      }

      test("credentials") {
        val res = RepositoryParser.repository(
          "snapshots-only:https://aws:pass@domain.d.codeartifact.us-east-1.amazonaws.com/maven/dir"
        )
        val expectedRes = Right(MavenRepository(
          "https://domain.d.codeartifact.us-east-1.amazonaws.com/maven/dir"
        ).copy(authentication = Some(Authentication("aws", "pass")), releases = false))
        assert(res == expectedRes)
      }

      test("Ivy repositories") {
        for (input <- Seq("ivy2Local", "ivy2local", "ivy2Cache"))
          assert(
            RepositoryParser.repository(s"releases-only:$input") ==
              Left("Only Maven repositories can be releases-only or snapshots-only")
          )
      }
    }
  }

}
