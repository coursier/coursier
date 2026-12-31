package coursier.cputil

import java.io.File
import java.nio.file.{Files, Paths}

import utest._

object ClassPathUtilTests extends TestSuite {

  val tests = Tests {
    test("elements") {
      val res      = ClassPathUtil.classPath(Seq("a.jar", "", "b").mkString(File.pathSeparator))
      val expected = Seq("a.jar", "b").map(Paths.get(_))
      assert(res == expected)
    }

    test("root directory") {
      // not the JARs of the current directory
      val file = Files.createTempFile(Paths.get(""), "coursier-class-path-tests", ".jar")
      try {
        val res = ClassPathUtil.classPath("/*")
        assert(!res.exists(_.getFileName == file.getFileName))
        assert(res.forall(_.isAbsolute))
      }
      finally Files.deleteIfExists(file)
    }

    test("wildcards and properties") {
      val dir   = Files.createTempDirectory("coursier-class-path-tests")
      val files = Seq("b.jar", "a.JAR", "c.txt").map(name => dir.resolve(name))
      try {
        files.foreach(f => Files.write(f, Array.emptyByteArray))
        sys.props("coursier.class-path-tests.dir") = dir.toString
        val expected = Seq("a.JAR", "b.jar").map(name => dir.resolve(name))
        for (suffix <- Seq("/*", "/*.jar")) {
          val res = ClassPathUtil.classPath("${coursier.class-path-tests.dir}" + suffix)
          assert(res == expected)
        }
      }
      finally {
        sys.props.remove("coursier.class-path-tests.dir")
        files.foreach(f => Files.deleteIfExists(f))
        Files.deleteIfExists(dir)
      }
    }
  }
}
