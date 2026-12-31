package coursier.cache.internal

/** Size of the console
  *
  * Asks the system for it each time, which is cheap, unlike what the JVM does. There's no need to
  * listen to window resize signals then.
  */
object ConsoleDim {
  private def size(): (Int, Int) = Console.size().getOrElse((80, 25))

  def width(): Int  = size()._1
  def height(): Int = size()._2
}
