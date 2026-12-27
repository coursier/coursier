package coursier.core

import coursier.util.{SaxHandler, Xml}

import java.util.Locale

package object compatibility {

  implicit class RichChar(val c: Char) extends AnyVal {
    def letterOrDigit = c.isLetterOrDigit
    def letter        = c.isLetter
  }

  private lazy val throwExceptions = java.lang.Boolean.getBoolean("coursier.core.throw-exceptions")

  def xmlParseSax(str: String, handler: SaxHandler): handler.type = {
    val handler0 = new XmlParser.Handler {
      def startElement(name: String, attributes: List[(String, String)]): Unit =
        handler.startElement(name)
      def characters(ch: Array[Char], start: Int, length: Int): Unit =
        handler.characters(ch, start, length)
      def endElement(name: String): Unit =
        handler.endElement(name)
    }
    new XmlParser(str, handler0, allowDoctype = true).parse()
    handler
  }

  // DOCTYPEs are rejected here, like scala-xml does on the JVM
  def xmlParseDom(s: String): Either[String, Xml.Node] = {
    val builder = new XmlTreeBuilder
    try {
      new XmlParser(s, builder, allowDoctype = false).parse()
      Right(builder.result())
    }
    catch {
      case e: XmlParseException if !throwExceptions =>
        Left(e.toString)
    }
  }

  def xmlParse(s: String): Either[String, Xml.Node] =
    xmlParseDom(s)

  def encodeURIComponent(s: String): String =
    new java.net.URI(null, null, null, -1, s, null, null).toASCIIString

  def coloredOutput: Boolean =
    // Same as coursier.paths.Util.useColorOutput()
    System.getenv("INSIDE_EMACS") == null &&
    Option(System.getenv("COURSIER_PROGRESS"))
      .map(_.toLowerCase(Locale.ROOT))
      .collect {
        case "true" | "1" | "enable"   => true
        case "false" | "0" | "disable" => false
      }
      .getOrElse {
        System.getenv("COURSIER_NO_TERM") == null
      }

  @deprecated("Unused internally, likely to be removed in the future", "2.0.0-RC6-19")
  def hasConsole: Boolean =
    coursier.core.compatibility.coloredOutput
}
