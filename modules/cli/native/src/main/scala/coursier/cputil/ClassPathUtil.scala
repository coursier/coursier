package coursier.cputil

import java.io.File
import java.nio.file.{Files, Path, Paths}
import java.util.Locale

import coursier.paths.Util

import scala.jdk.CollectionConverters._

/** Scala Native counterpart of the class-path-util library, that isn't published for it */
object ClassPathUtil {

  private val allJarsSuffixes =
    Seq("/", File.separator)
      .distinct
      .flatMap(sep => Seq("*", "*.jar").map(sep + _))

  private def allJarsOf(dir: Path): Seq[Path] =
    if (Files.isDirectory(dir)) {
      // On Windows, Scala Native can't list the root directory if it has no drive
      val stream =
        Files.list(if (dir.getParent == null && dir.getRoot != null) dir.toAbsolutePath else dir)
      try
        stream
          .iterator()
          .asScala
          .filter(_.toString.toLowerCase(Locale.ROOT).endsWith(".jar"))
          .toVector
          .sortBy(_.getFileName.toString)
      finally stream.close()
    }
    else
      Nil

  /** Splits a class path, substituting `${…}` Java properties, and expanding `dir` wildcards */
  def classPath(input: String): Seq[Path] =
    Util.substituteProperties(input, key => sys.props.get(key))
      .split(File.pathSeparator)
      .toSeq
      .filter(_.nonEmpty)
      .flatMap { elem =>
        val lowerCaseElem = elem.toLowerCase(Locale.ROOT)
        allJarsSuffixes.find(lowerCaseElem.endsWith(_)) match {
          // keep the separator, for the root directory
          case Some(suffix) => allJarsOf(Paths.get(elem.dropRight(suffix.length - 1)))
          case None         => Seq(Paths.get(elem))
        }
      }
}
