package coursierbuild

import java.util.Properties

import scala.util.Using

object ScalafixVersion {

  /** Scalafix version that `fix` runs
    *
    * mill-scalafix fetches the Scalafix version that the scalafix-interfaces JAR of the build class
    * path declares, which is the one in the build.mill header.
    */
  def running: String = {
    val resource = "scalafix-interfaces.properties"
    val props    = new Properties
    val stream = classOf[scalafix.interfaces.Scalafix].getClassLoader.getResourceAsStream(resource)
    if (stream == null)
      sys.error(s"$resource not found in the build class path")
    Using.resource(stream)(props.load)
    Option(props.getProperty("scalafixVersion")).getOrElse(
      sys.error(s"No scalafixVersion in $resource")
    )
  }

  /** Fails if Deps.scalafixCore isn't the Scalafix version that `fix` runs */
  def check(): Unit = {
    val running0 = running
    val core     = Deps.scalafixCore.version
    if (core != running0)
      sys.error(
        s"Deps.scalafixCore ($core) doesn't match the Scalafix version that runs ($running0, " +
          "from scalafix-interfaces in the build.mill header): update one or the other"
      )
  }
}
