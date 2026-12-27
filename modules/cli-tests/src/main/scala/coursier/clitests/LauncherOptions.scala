package coursier.clitests

trait LauncherOptions {
  def acceptsDOptions: Boolean
  def acceptsJOptions: Boolean

  /** Whether the launcher was built with Scala Native, and lacks some of the JVM-specific features
    */
  def isScalaNative: Boolean = false
}
