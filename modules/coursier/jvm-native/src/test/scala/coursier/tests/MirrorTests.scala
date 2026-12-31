package coursier.tests

import java.nio.file.Path

import coursier.Resolve
import coursier.params.MirrorConfFile
import coursier.util.StringInterpolators._
import utest._

import coursier.tests.AssertCompat.assert
import scala.annotation.nowarn
import scala.async.Async.{async, await}

object MirrorTests extends TestSuite {

  import TestHelpers.{ec, cache, validateDependencies}

  // not resources, as Scala Native doesn't support Class#getResource
  private val mirrorProperties =
    """jcenter.from=https://repo1.maven.org/maven2
      |jcenter.to=https://jcenter.bintray.com
      |""".stripMargin

  private val mirrorConfig =
    """{
      |  "repositories": {
      |    "mirrors": [
      |      "https://jcenter.bintray.com = https://repo1.maven.org/maven2"
      |    ]
      |  }
      |}
      |""".stripMargin

  private def tmpFile(name: String, content: String): Path =
    os.temp(content, prefix = "coursier-mirror-tests-", suffix = s"-$name").toNIO

  val tests = Tests {
    test("read") {
      val path            = tmpFile("empty-mirror.properties", "").toString
      val f               = MirrorConfFile(path)
      val mirrors         = f.mirrors()
      val expectedMirrors = Seq()
      assert(mirrors == expectedMirrors)
    }

    test("resolve") {

      // checks the deprecated mirror file API
      @nowarn("cat=deprecation")
      def run(file: MirrorConfFile) = async {
        val res = await {
          Resolve()
            .noMirrors
            .copy(cache = cache)
            .addMirrorConfFiles(file)
            .addDependencies(dep"com.github.alexarchambault:argonaut-shapeless_6.2_2.12:1.2.0-M10")
            .future()
        }

        await(validateDependencies(res))

        val artifacts = res.artifacts()
        assert(artifacts.forall(_.url.startsWith("https://jcenter.bintray.com")))
      }

      test("property file") {
        val file = tmpFile("test-mirror.properties", mirrorProperties)
        run(MirrorConfFile(file.toString))
      }

      // checks the deprecated configuration file API
      @nowarn("cat=deprecation")
      def runConfFile(file: Path) = async {
        val res = await {
          Resolve()
            .noMirrors
            .copy(cache = cache)
            .addConfFiles(file)
            .addDependencies(dep"com.github.alexarchambault:argonaut-shapeless_6.2_2.12:1.2.0-M10")
            .future()
        }

        await(validateDependencies(res))

        val artifacts = res.artifacts()
        assert(artifacts.forall(_.url.startsWith("https://jcenter.bintray.com")))
      }

      test("conf file") {
        runConfFile(tmpFile("test-mirror.json", mirrorConfig))
      }
    }
  }

}
