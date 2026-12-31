package coursier.tests

abstract class PlatformTestHelpers extends JvmNativeTestHelpers {

  def maybePrintConsistencyDiff(fromOrdered: Seq[String], fromMinimized: Seq[String]): Unit = ()
}
