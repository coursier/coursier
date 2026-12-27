package coursier.paths

import java.io.File
import java.nio.charset.Charset
import java.nio.file.{Files, Paths}
import java.util.{AbstractMap, ArrayList, List => JList, Map => JMap}

import coursier.cache.internal.FileUtil

/** Scala Native counterpart of the `coursier.paths.Jep` Java class of the `paths` module */
object Jep {

  class JepException(message: String) extends Exception(message)

  private def existsInPath(exec: String): Boolean =
    Option(System.getenv("PATH")).getOrElse("")
      .split(File.pathSeparator)
      .exists(dir => Files.exists(Paths.get(dir).resolve(exec)))

  private def nonEmpty(value: String): Option[String] =
    Option(value).filter(_.nonEmpty)

  private def output(command: String*): String = {
    val process = new ProcessBuilder(command *)
      .redirectInput(ProcessBuilder.Redirect.PIPE)
      .redirectOutput(ProcessBuilder.Redirect.PIPE)
      .redirectError(ProcessBuilder.Redirect.INHERIT)
      .start()
    process.getOutputStream.close() // close sub-process stdin
    val output  = new String(FileUtil.readFully(process.getInputStream), Charset.defaultCharset())
    val retCode = process.waitFor()
    if (retCode != 0) {
      val suffix = if (output.isEmpty) "" else System.lineSeparator() + output
      throw new JepException(
        s"Error running ${command.mkString(" ")} (return code: $retCode)$suffix"
      )
    }
    output
  }

  private def locationLinePrefix = "Location: "

  def location(): File =
    nonEmpty(System.getenv("JEP_LOCATION"))
      .orElse(nonEmpty(System.getProperty("jep.location")))
      .map(new File(_))
      .getOrElse {
        val pip     = if (existsInPath("pip3")) "pip3" else "pip"
        val output0 = output(pip, "show", "jep")
        val base = output0
          .linesIterator
          .find(_.startsWith(locationLinePrefix))
          .map(_.stripPrefix(locationLinePrefix))
          .getOrElse {
            throw new JepException(s"No location found in $pip show jep output:$output0")
          }
        new File(new File(base), "jep")
      }

  /** Path to the jep JAR in `jepDirectory`, null if there's none */
  def jar(jepDirectory: File): File = {
    val jars = Option(jepDirectory.listFiles()).toSeq.flatten.filter { f =>
      f.isFile && f.getName.startsWith("jep-") && f.getName.endsWith(".jar")
    }
    if (jars.lengthCompare(1) > 0)
      throw new JepException(
        s"Found too many jars in $jepDirectory: ${jars.map(_.getName).mkString(", ")}"
      )
    jars.headOption.orNull
  }

  def pythonHome(): String =
    nonEmpty(System.getenv("PYTHONHOME"))
      .orElse(nonEmpty(System.getProperty("python.home")))
      .getOrElse {
        val python = if (existsInPath("python3")) "python3" else "python"
        output(python, "-c", "import sys;print(sys.prefix)").trim
      }

  def pythonProperties(): JList[JMap.Entry[String, String]] = {
    val jnaLibraryPath = new File(new File(pythonHome()), "lib").getAbsolutePath
    val list           = new ArrayList[JMap.Entry[String, String]]
    list.add(new AbstractMap.SimpleEntry("jna.library.path", jnaLibraryPath))
    list.add(new AbstractMap.SimpleEntry("jna.nosys", "false"))
    list
  }
}
