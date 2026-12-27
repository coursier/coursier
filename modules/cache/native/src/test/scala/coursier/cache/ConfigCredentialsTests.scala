package coursier.cache

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import coursier.credentials.{DirectCredentials, Password}
import utest._

object ConfigCredentialsTests extends TestSuite {

  val tests = Tests {
    test("Scala CLI config") {
      TestUtil.withTmpDir0 { dir =>
        val conf = dir.resolve("config.json")
        val content =
          """{
            |  "repositories": {
            |    "credentials": [
            |      {
            |        "host": "repo.corp.com",
            |        "user": "value:alex",
            |        "password": "value:1234",
            |        "realm": "the realm",
            |        "httpsOnly": true
            |      }
            |    ]
            |  }
            |}
            |""".stripMargin
        Files.write(conf, content.getBytes(StandardCharsets.UTF_8))

        val res = CacheEnv.credentialsFromConfig(conf)
        val expected = Seq(
          DirectCredentials(
            "repo.corp.com",
            Some("alex"),
            Some(Password("1234")),
            Some("the realm"),
            DirectCredentials.defaultOptional,
            DirectCredentials.defaultMatchHost,
            httpsOnly = true,
            DirectCredentials.defaultPassOnRedirect
          )
        )
        assert(res == expected)
      }
    }
    test("no file") {
      TestUtil.withTmpDir0 { dir =>
        assert(CacheEnv.credentialsFromConfig(dir.resolve("config.json")).isEmpty)
      }
    }
  }
}
