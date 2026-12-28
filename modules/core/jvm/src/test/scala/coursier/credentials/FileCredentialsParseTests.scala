package coursier.credentials

import java.io.File

import utest._

object FileCredentialsParseTests extends TestSuite {

  val tests = Tests {

    test {

      val credFilePath = Option(getClass.getResource("/simple-credentials.properties"))
        .map(u => new File(u.toURI).getAbsolutePath)
        .getOrElse {
          throw new Exception("simple-credentials.properties resource not found")
        }
      val credFile = new File(credFilePath)
      assert(credFile.exists())

      val parsed = FileCredentials(credFilePath).get().sortBy(_.usernameOpt.getOrElse(""))
      val expected = Seq(
        DirectCredentials("127.0.0.1", "secure", "sEcUrE", Some("secure realm")).copy(
          optional = true,
          httpsOnly = true
        ),
        DirectCredentials("127.0.0.1", "simple", "SiMpLe", Some("simple realm")).copy(
          optional = true,
          httpsOnly = false
        )
      )

      assert(parsed == expected)
    }

    test("transparent") {
      val parsed = FileCredentials.parse(
        """gh.username=x
          |gh.password=tok
          |gh.host=maven.pkg.github.com
          |gh.transparent=true
          |""".stripMargin,
        "test"
      )
      val expected = Seq(
        DirectCredentials("maven.pkg.github.com", "x", "tok").copy(transparent = true)
      )
      assert(parsed == expected)
    }

  }

}
