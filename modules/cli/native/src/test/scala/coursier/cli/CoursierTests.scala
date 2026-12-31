package coursier.cli

import utest._

object CoursierTests extends TestSuite {

  val tests = Tests {
    test("-J arguments") {
      val prop = "coursier.cli.tests.jvm-args"
      try {
        val res = Coursier.processJvmArgs(
          Array("launch", s"-J-D$prop=a", "app", "--", s"-J-D$prop=b", "--", "-J-Xmx1g")
        )
        val expected = Seq("launch", "app", "--", s"-J-D$prop=b", "--", "-J-Xmx1g")
        assert(res.toSeq == expected)
        assert(System.getProperty(prop) == "a")
      }
      finally System.clearProperty(prop)
    }
  }
}
