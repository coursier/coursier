package coursier.tests.parse

import coursier.parse._
import coursier.credentials.DirectCredentials
import utest._

object CredentialsParserTests extends TestSuite {

  val tests = Tests {

    test("simple") {
      val s   = "artifacts.foo.com(tha realm) alex:my-pass"
      val res = CredentialsParser.parse(s)
      val expectedRes =
        Right(DirectCredentials(
          "artifacts.foo.com",
          "alex",
          "my-pass"
        ).copy(realm = Some("tha realm")))
      assert(res == expectedRes)
    }

    test("noRealm") {
      val s           = "artifacts.foo.com alex:my-pass"
      val res         = CredentialsParser.parse(s)
      val expectedRes = Right(DirectCredentials("artifacts.foo.com", "alex", "my-pass"))
      assert(res == expectedRes)
    }

    test("port") {
      val s           = "artifacts.foo.com:8443 alex:my-pass"
      val res         = CredentialsParser.parse(s)
      val expectedRes = Right(DirectCredentials("artifacts.foo.com:8443", "alex", "my-pass"))
      assert(res == expectedRes)
    }

    test("scheme and port") {
      val s   = "http://artifacts.foo.com:8081(tha realm) alex:my-pass"
      val res = CredentialsParser.parse(s)
      val expectedRes =
        Right(DirectCredentials(
          "http://artifacts.foo.com:8081",
          "alex",
          "my-pass"
        ).copy(realm = Some("tha realm")))
      assert(res == expectedRes)
    }

    test("space in user name") {
      val s   = "artifacts.foo.com(tha realm) alex a:my-pass"
      val res = CredentialsParser.parse(s)
      val expectedRes =
        Right(DirectCredentials(
          "artifacts.foo.com",
          "alex a",
          "my-pass"
        ).copy(realm = Some("tha realm")))
      assert(res == expectedRes)
    }

    test("special chars in password") {
      val s   = "artifacts.foo.com(tha realm) alex:$%_^12//,.;:"
      val res = CredentialsParser.parse(s)
      val expectedRes =
        Right(DirectCredentials(
          "artifacts.foo.com",
          "alex",
          "$%_^12//,.;:"
        ).copy(realm = Some("tha realm")))
      assert(res == expectedRes)
    }

    test("seq") {
      test("empty") {
        val res         = CredentialsParser.parseSeq("").either
        val expectedRes = Right(Seq())
        assert(res == expectedRes)
      }

      test("one") {
        val res = CredentialsParser.parseSeq("artifacts.foo.com alex:my-pass").either
        val expectedRes =
          Right(Seq(DirectCredentials("artifacts.foo.com", "alex", "my-pass")))
        assert(res == expectedRes)
      }

      test("several") {
        val res = CredentialsParser.parseSeq(
          """artifacts.foo.com alex:my-pass
            |
            |  artifacts.foo.com(tha realm) alex a:my-pass
            |artifacts.foo.com(tha realm) alex:$%_^12//,.;:   """.stripMargin
        ).either
        val expectedRes = Right {
          Seq(
            DirectCredentials("artifacts.foo.com", "alex", "my-pass"),
            DirectCredentials(
              "artifacts.foo.com",
              "alex a",
              "my-pass"
            ).copy(realm = Some("tha realm")),
            DirectCredentials(
              "artifacts.foo.com",
              "alex",
              "$%_^12//,.;:   "
            ).copy(realm = Some("tha realm"))
          )
        }
        assert(res == expectedRes)
      }
    }

    test("options") {
      test("transparent") {
        val res = CredentialsParser.parse("maven.pkg.github.com[transparent=true] x:tok")
        val expectedRes = Right(
          DirectCredentials("maven.pkg.github.com", "x", "tok").copy(transparent = true)
        )
        assert(res == expectedRes)
      }
      test("several, with realm") {
        val res = CredentialsParser.parse(
          "http://artifacts.foo.com:8081(tha realm)[ auto=false, pass-on-redirect=true ] alex:my-pass"
        )
        val expectedRes = Right(
          DirectCredentials("http://artifacts.foo.com:8081", "alex", "my-pass").copy(
            realm = Some("tha realm"),
            matchHost = false,
            passOnRedirect = true
          )
        )
        assert(res == expectedRes)
      }
      test("https-only") {
        val res = CredentialsParser.parse("nexus.local[https-only=false] alex:my-pass")
        assert(res.map(_.httpsOnly) == Right(false))
      }
      test("empty") {
        val res = CredentialsParser.parse("artifacts.foo.com[] alex:my-pass")
        assert(res == Right(DirectCredentials("artifacts.foo.com", "alex", "my-pass")))
      }
      test("brackets in password") {
        val res = CredentialsParser.parse("artifacts.foo.com alex:my[pass]")
        assert(res == Right(DirectCredentials("artifacts.foo.com", "alex", "my[pass]")))
      }
      test("unknown option") {
        val res = CredentialsParser.parse("artifacts.foo.com[foo=true] alex:my-pass")
        assert(res.left.exists(_.contains("Unknown credentials option 'foo'")))
      }
      test("invalid value") {
        val res = CredentialsParser.parse("artifacts.foo.com[auto=nope] alex:my-pass")
        assert(res.isLeft)
      }
      test("no value") {
        val res = CredentialsParser.parse("artifacts.foo.com[auto] alex:my-pass")
        assert(res.isLeft)
      }
    }

  }

}
