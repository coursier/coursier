package coursier.paths

import java.io.File
import java.nio.file.Files
import java.util.{Arrays, Collections, List => JList, Properties}

import scala.jdk.CollectionConverters._

/** Scala Native counterpart of the `coursier.paths.Mirror` Java class of the `paths` module.
  *
  * Only what reading mirror configuration files needs is implemented.
  */
final class Mirror private (from0: JList[String], to0: String, type0: String) {
  def from(): JList[String] = from0
  def to(): String          = to0
  def `type`(): String      = type0

  override def toString: String = s"Mirror($from0, $to0, $type0)"
}

object Mirror {

  object Types {
    final val MAVEN = "maven"
    final val TREE  = "tree"
  }

  final class MirrorPropertiesException(message: String, cause: Throwable)
      extends Exception(message, cause) {
    def this(message: String) = this(message, null)
  }

  def of(from: JList[String], to: String, `type`: String): Mirror =
    new Mirror(Collections.unmodifiableList(from), to, `type`)

  def defaultConfigFiles(
    fromEnv: String,
    fromProps: String,
    configDirs: Array[File]
  ): Array[File] =
    if (fromEnv != null && !fromEnv.isEmpty) Array(new File(fromEnv))
    else if (fromProps != null && !fromProps.isEmpty) Array(new File(fromProps))
    else configDirs.map(new File(_, "mirror.properties"))

  def extraConfigFile(fromEnv: String, fromProps: String): File =
    if (fromEnv != null) new File(fromEnv)
    else if (fromProps != null) new File(fromProps)
    else null

  def parse(file: File): JList[Mirror] = {
    val props = new Properties
    val is    = Files.newInputStream(file.toPath)
    try props.load(is)
    finally is.close()

    try parse(props)
    catch {
      case ex: MirrorPropertiesException =>
        throw new MirrorPropertiesException(s"Parsing $file", ex)
    }
  }

  def parse(props: Properties): JList[Mirror] = {
    val mirrors = props.stringPropertyNames().asScala.toVector.filter(_.endsWith(".to")).map {
      toProp =>
        val prefix  = toProp.stripSuffix(".to")
        val rawFrom = props.getProperty(s"$prefix.from")
        if (rawFrom == null)
          throw new MirrorPropertiesException(s"Property $prefix.from not found")
        val from  = rawFrom.split(';').filter(_.nonEmpty).map(_.stripSuffix("/"))
        val to    = props.getProperty(toProp).stripSuffix("/")
        val type0 = props.getProperty(s"$prefix.type", Types.TREE)
        if (type0 != Types.MAVEN && type0 != Types.TREE)
          throw new MirrorPropertiesException(s"Invalid value for property $prefix.type")
        of(Arrays.asList(from: _*), to, type0)
    }
    mirrors.asJava
  }
}
