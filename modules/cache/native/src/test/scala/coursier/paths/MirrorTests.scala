package coursier.paths

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import coursier.cache.TestUtil
import utest._

import scala.jdk.CollectionConverters._

object MirrorTests extends TestSuite {

  private def parse(content: String): Seq[(Seq[String], String, String)] =
    TestUtil.withTmpDir0 { dir =>
      val f = dir.resolve("mirror.properties")
      Files.write(f, content.getBytes(StandardCharsets.UTF_8))
      Mirror.parse(f.toFile).asScala.toVector.map(m =>
        (m.from().asScala.toVector, m.to(), m.`type`())
      )
    }

  val tests = Tests {
    test("parse") {
      val res = parse(
        """google.from=https://repo1.maven.org/maven2/;https://repo.maven.apache.org/maven2
          |google.to=https://maven-central.storage-download.googleapis.com/repos/central/data/
          |corp.type=maven
          |corp.from=*
          |corp.to=https://repo.corp.com
          |""".stripMargin
      )
      val expected = Set(
        (
          Seq("https://repo1.maven.org/maven2", "https://repo.maven.apache.org/maven2"),
          "https://maven-central.storage-download.googleapis.com/repos/central/data",
          "tree"
        ),
        (Seq("*"), "https://repo.corp.com", "maven")
      )
      assert(res.toSet == expected)
    }
    test("errors") {
      val noFrom = assertThrows[Mirror.MirrorPropertiesException](parse("a.to=https://b.com"))
      assert(noFrom.getCause.getMessage == "Property a.from not found")
      assertThrows[Mirror.MirrorPropertiesException] {
        parse("a.from=https://a.com\na.to=https://b.com\na.type=foo")
      }
    }
    test("config files") {
      val dirs = Array(new File("a"), new File("b"))
      val res  = Mirror.defaultConfigFiles(null, "", dirs).toSeq
      assert(res == dirs.toSeq.map(new File(_, "mirror.properties")))
      assert(Mirror.defaultConfigFiles("env", "prop", dirs).toSeq == Seq(new File("env")))
      assert(Mirror.defaultConfigFiles(null, "prop", dirs).toSeq == Seq(new File("prop")))
      assert(Mirror.extraConfigFile(null, null) == null)
    }
  }
}
