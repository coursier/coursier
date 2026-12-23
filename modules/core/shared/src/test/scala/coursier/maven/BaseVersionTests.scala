package coursier.maven

import coursier.version.Version
import utest._

object BaseVersionTests extends TestSuite {

  private def baseVersion(version: String): String =
    MavenRepositoryInternal.toBaseVersion(Version(version))

  val tests = Tests {
    test("timestamped snapshot") {
      assert(baseVersion("1.0-20200101.120000-1") == "1.0-SNAPSHOT")
      assert(baseVersion("0.7.1-20261221.200100-8") == "0.7.1-SNAPSHOT")
      assert(baseVersion("1.0-RC1-20200101.120000-12") == "1.0-RC1-SNAPSHOT")
    }
    test("bare timestamp") {
      assert(baseVersion("20200101.120000-1") == "SNAPSHOT")
    }
    test("other versions are left as is") {
      assert(baseVersion("1.0-SNAPSHOT") == "1.0-SNAPSHOT")
      assert(baseVersion("1.0.2") == "1.0.2")
      assert(baseVersion("2020.01.01-1") == "2020.01.01-1")
      assert(baseVersion("1.0-20200101.120000") == "1.0-20200101.120000")
    }
  }
}
