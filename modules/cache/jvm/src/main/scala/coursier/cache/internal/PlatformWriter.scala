package coursier.cache.internal

import java.io.Writer

private[cache] object PlatformWriter {

  /** The writers of the JDK can already be used from several threads */
  def threadSafe(out: Writer): Writer = out
}
