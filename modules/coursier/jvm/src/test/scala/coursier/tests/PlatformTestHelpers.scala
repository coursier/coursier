package coursier.tests

import com.github.difflib.{DiffUtils, UnifiedDiffUtils}

import scala.jdk.CollectionConverters._

abstract class PlatformTestHelpers extends JvmNativeTestHelpers {

  def maybePrintConsistencyDiff(fromOrdered: Seq[String], fromMinimized: Seq[String]): Unit = {
    val patch = DiffUtils.diff(fromOrdered.asJava, fromMinimized.asJava)
    val diff = UnifiedDiffUtils.generateUnifiedDiff(
      "ordered-dependencies",
      "minimized-dependencies",
      fromOrdered.asJava,
      patch,
      3
    )
    for (l <- diff.asScala) {
      val colorOpt =
        if (l.startsWith("@")) Some(Console.BLUE)
        else if (l.startsWith("-")) Some(Console.RED)
        else if (l.startsWith("+")) Some(Console.GREEN)
        else None
      System.err.println(
        colorOpt.getOrElse("") + l + colorOpt.map(_ => Console.RESET).getOrElse("")
      )
    }
  }
}
