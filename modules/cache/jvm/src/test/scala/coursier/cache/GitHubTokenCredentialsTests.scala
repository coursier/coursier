package coursier.cache

import coursier.credentials.{DirectCredentials, GitHubTokenCredentials, Password}
import coursier.util.Task
import utest._

object GitHubTokenCredentialsTests extends TestSuite {

  private val githubUrl =
    "https://maven.pkg.github.com/coursier/coursier/io/get-coursier/coursier_3/maven-metadata.xml"

  private def env(values: (String, String)*): String => Option[String] =
    values.toMap.get(_)

  private def credentialsFor(cache: FileCache[Task], url: String): Option[DirectCredentials] =
    cache.allCredentials.unsafeRun(wrapExceptions = true)(cache.ec).find(_.autoMatches(url, None))

  private def cache(dir: os.Path): FileCache[Task] =
    FileCache[Task]((dir / "cache").toIO).noCredentials

  val tests = Tests {

    test("env") {
      test("GITHUB_TOKEN") {
        val res = CacheEnv.githubTokenCredentials(env("GITHUB_TOKEN" -> "abc"))
        assert(res == Seq(GitHubTokenCredentials("abc")))
      }
      test("GH_TOKEN") {
        val res = CacheEnv.githubTokenCredentials(env("GH_TOKEN" -> " abc\n"))
        assert(res == Seq(GitHubTokenCredentials("abc")))
      }
      test("GITHUB_TOKEN first") {
        val res =
          CacheEnv.githubTokenCredentials(env("GH_TOKEN" -> "gh", "GITHUB_TOKEN" -> "github"))
        assert(res == Seq(GitHubTokenCredentials("github")))
      }
      test("empty GITHUB_TOKEN ignored") {
        val res = CacheEnv.githubTokenCredentials(env("GITHUB_TOKEN" -> "", "GH_TOKEN" -> "gh"))
        assert(res == Seq(GitHubTokenCredentials("gh")))
      }
      test("none") {
        val res = CacheEnv.githubTokenCredentials(env("OTHER" -> "abc"))
        assert(res.isEmpty)
      }
    }

    test("token not printed") {
      assert(!GitHubTokenCredentials("s3cret").toString.contains("s3cret"))
    }

    test("only sent to GitHub Packages over HTTPS") {
      val creds = GitHubTokenCredentials("abc").get()
      assert(creds.length == 1)
      val c = creds.head
      assert(c.autoMatches(githubUrl, None))
      assert(!c.autoMatches(githubUrl.replace("https://", "http://"), None))
      assert(!c.autoMatches("https://repo1.maven.org/maven2/foo/maven-metadata.xml", None))
      assert(!c.autoMatches("https://github.com/coursier/coursier", None))
      assert(!c.autoMatches("https://maven.pkg.github.com:8443/coursier/coursier/foo", None))
      assert(c.authentication.passOnRedirect == false)
      // no user name in cache paths
      assert(c.transparent)
      assert(c.authentication.cachePathUserOpt.isEmpty)
    }

    test("used when nothing else matches") {
      TestUtil.withTmpDir { dir =>
        val c   = cache(dir).addCredentials(GitHubTokenCredentials("abc"))
        val res = credentialsFor(c, githubUrl).flatMap(_.passwordOpt)
        assert(res == Some(Password("abc")))
      }
    }

    test("explicit credentials take precedence, even added after it") {
      TestUtil.withTmpDir { dir =>
        val c = cache(dir).addCredentials(
          GitHubTokenCredentials("from-env"),
          DirectCredentials("maven.pkg.github.com", "user", "explicit")
        )
        val res = credentialsFor(c, githubUrl).map(c => (c.usernameOpt, c.passwordOpt))
        assert(res == Some((Some("user"), Some(Password("explicit")))))
      }
    }
  }
}
