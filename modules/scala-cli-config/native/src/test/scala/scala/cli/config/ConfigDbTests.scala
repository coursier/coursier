package scala.cli.config

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import utest._

object ConfigDbTests extends TestSuite {

  private def parse(json: String): ConfigDb =
    ConfigDb(json.getBytes(StandardCharsets.UTF_8)).fold(e => throw e, identity)

  private def value[T](db: ConfigDb, key: Key[T]): Option[T] =
    db.get(key).fold(e => throw e, identity)

  private def withTmpDir[T](f: Path => T): T = {
    val dir = Files.createTempDirectory("scala-cli-config-tests")
    try f(dir)
    finally {
      Files.deleteIfExists(dir.resolve("conf/config.json"))
      Files.deleteIfExists(dir.resolve("conf"))
      Files.deleteIfExists(dir)
    }
  }

  val tests = Tests {
    test("read") {
      val db = parse(
        """{
          |  "repositories": {
          |    "default": ["central", "https://repo.corp.com/maven"],
          |    "credentials": [
          |      {
          |        "host": "repo.corp.com",
          |        "user": "value:alex",
          |        "password": "value:1234",
          |        "httpsOnly": true
          |      }
          |    ]
          |  }
          |}
          |""".stripMargin
      )
      val repositories = value(db, Keys.defaultRepositories)
      assert(repositories == Some(List("central", "https://repo.corp.com/maven")))
      assert(value(db, Keys.repositoriesMirrors).isEmpty)

      val credentials = value(db, Keys.repositoryCredentials).getOrElse(Nil)
      assert(credentials.map(_.host) == List("repo.corp.com"))
      assert(credentials.flatMap(_.user).map(_.get().value) == List("alex"))
      assert(credentials.flatMap(_.password).map(_.get().value) == List("1234"))
      assert(credentials.map(_.httpsOnly) == List(Some(true)))
      assert(credentials.map(_.matchHost) == List(None))
    }

    test("malformed") {
      val res = ConfigDb("{".getBytes(StandardCharsets.UTF_8))
      assert(res.isLeft)
    }

    test("missing file") {
      withTmpDir { dir =>
        val db = ConfigDb.open(dir.resolve("conf/config.json")).fold(e => throw e, identity)
        assert(db.rawEntries.isEmpty)
      }
    }

    test("write") {
      withTmpDir { dir =>
        val path = dir.resolve("conf/config.json")
        val db   = ConfigDb.empty
        db.setFromString(Keys.proxyAddress, Seq("http://localhost:3128"))
        db.setFromString(Keys.proxyPassword, Seq("value:1234"))
        val saved = db.save(path)
        assert(saved.isRight)

        val content = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        val expected =
          """{
            |  "httpProxy": {
            |    "address": "http://localhost:3128",
            |    "password": "value:1234"
            |  }
            |}
            |""".stripMargin
        assert(content == expected)

        val db0 = ConfigDb.open(path).fold(e => throw e, identity)
        assert(value(db0, Keys.proxyAddress) == Some("http://localhost:3128"))
        assert(value(db0, Keys.proxyPassword).map(_.get().value) == Some("1234"))
      }
    }
  }
}
