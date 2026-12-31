package coursier.cache

import utest._

object BasicRealmTests extends TestSuite {

  private def realm(header: String): Option[String] =
    CacheUrl.BasicRealm.unapply(header)

  val tests = Tests {
    test("simple") {
      val res = realm("""Basic realm="Sonatype Nexus Repository Manager"""")
      assert(res == Some("Sonatype Nexus Repository Manager"))
    }
    test("other parameters") {
      val res = realm("""Basic realm="SomeRealm", charset="UTF-8"""")
      assert(res == Some("SomeRealm"))
    }
    test("case insensitive") {
      val res = realm("""BASIC charset="UTF-8", realm="SomeRealm"""")
      assert(res == Some("SomeRealm"))
    }
    test("not basic") {
      val res = realm("""Bearer realm="SomeRealm"""")
      assert(res == None)
    }
  }
}
