package coursier.launcher

import java.io.File
import java.nio.file.Path

/** Class relocation ("shading"), only supported on the JVM: it relies on jarjar-abrams and ASM */
object Shading {

  private[coursier] def isSupported: Boolean = false

  def shadeJars(
    inputs: Seq[File],
    output: Path,
    rules: Seq[ShadingRule],
    verbose: Boolean = false
  ): Unit =
    throw new UnsupportedOperationException("Shading is not supported by this launcher")
}
