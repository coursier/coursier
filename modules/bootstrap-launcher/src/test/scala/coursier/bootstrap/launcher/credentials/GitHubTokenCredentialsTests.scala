package coursier.bootstrap.launcher.credentials

import java.net.URL

import utest._

import scala.jdk.CollectionConverters._

object GitHubTokenCredentialsTests extends TestSuite {

  val tests = Tests {
    test("only sent to GitHub Packages over HTTPS") {
      val creds = new GitHubTokenCredentials("abc").get().asScala.toList
      assert(creds.length == 1)
      val c                    = creds.head
      def matches(url: String) = c.urlMatches(new URL(url))
      assert(matches("https://maven.pkg.github.com/coursier/coursier/a/b/1.0/b-1.0.jar"))
      assert(!matches("http://maven.pkg.github.com/coursier/coursier/a/b/1.0/b-1.0.jar"))
      assert(!matches("https://maven.pkg.github.com:8443/coursier/coursier/a/b/1.0/b-1.0.jar"))
      assert(!matches("https://repo1.maven.org/maven2/a/b/1.0/b-1.0.jar"))
      assert(!matches("https://github-registry-files.githubusercontent.com/123/456"))
      assert(c.isMatchHost)
      assert(!c.isPassOnRedirect)
      assert(c.getPasswordOpt.get().getValue == "abc")
    }

    test("token not printed") {
      assert(!new GitHubTokenCredentials("s3cret").toString.contains("s3cret"))
    }
  }
}
