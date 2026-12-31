package coursier.clitests

object PackDockerTests extends DockerTests {
  val launcher      = LauncherTestUtil.launcher
  def isNative      = LauncherTestUtil.isNative
  def isScalaNative = LauncherTestUtil.isScalaNative
}
