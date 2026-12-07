package coursierbuild

import java.nio.charset.StandardCharsets

import scala.util.Using

object CoursierProperties {

  private def resourcePath = "coursierbuild/coursier-properties.txt"

  /** Coursier system properties, that shouldn't be shaded
    *
    * JarJar remaps string constants that look like class names, so that these would be renamed to
    * `coursierapi.shaded.coursier.…` without specific rules, see
    * [[https://github.com/coursier/interface/issues/477]].
    *
    * Read from the `coursierbuild/coursier-properties.txt` resource, under `mill-build/resources`.
    */
  lazy val list: Seq[String] = {
    val content = Using.resource(
      Option(getClass.getClassLoader.getResourceAsStream(resourcePath)).getOrElse {
        sys.error(s"Resource $resourcePath not found")
      }
    ) { is =>
      new String(is.readAllBytes(), StandardCharsets.UTF_8)
    }
    content
      .linesIterator
      .map(_.trim)
      .filter(line => line.nonEmpty && !line.startsWith("#"))
      .toVector
  }

}
