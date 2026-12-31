package coursier.core.compatibility

import coursier.util.Xml

import scala.collection.mutable.ListBuffer

/** Builds an [[Xml.Node]] out of parser events */
private[compatibility] final class XmlTreeBuilder extends XmlParser.Handler {

  import XmlTreeBuilder._

  private var stack = List.empty[PartialElement]
  private var root  = Option.empty[Xml.Node]

  def startElement(name: String, attributes: List[(String, String)]): Unit = {
    val (declarations, actualAttributes) = attributes.partition {
      case (k, _) => k == "xmlns" || k.startsWith("xmlns:")
    }
    val parentNamespaces = stack.headOption.fold(defaultNamespaces)(_.namespaces)
    val namespaces = parentNamespaces ++ declarations.map {
      case (k, v) => k.stripPrefix("xmlns").stripPrefix(":") -> v
    }
    val attributes0 = actualAttributes.map {
      case (k, v) =>
        val (prefix, localName) = splitName(k)
        (namespaces.getOrElse(prefix, ""), localName, v)
    }
    stack = new PartialElement(splitName(name)._2, attributes0, namespaces) :: stack
  }

  def characters(ch: Array[Char], start: Int, length: Int): Unit =
    for (elem <- stack.headOption)
      elem.addText(ch, start, length)

  def endElement(name: String): Unit = {
    val elem = stack.head
    stack = stack.tail
    val node = new ElementNode(elem.label, elem.attributes, elem.children())
    stack.headOption match {
      case Some(parent) => parent.addChild(node)
      case None         => root = Some(node)
    }
  }

  def result(): Xml.Node =
    root.getOrElse(Xml.Node.empty)
}

private[compatibility] object XmlTreeBuilder {

  private val defaultNamespaces = Map("xml" -> "http://www.w3.org/XML/1998/namespace")

  private def splitName(name: String): (String, String) = {
    val idx = name.indexOf(':')
    if (idx < 0) ("", name)
    else (name.substring(0, idx), name.substring(idx + 1))
  }

  private final class PartialElement(
    val label: String,
    val attributes: Seq[(String, String, String)],
    val namespaces: Map[String, String]
  ) {
    private val children0 = new ListBuffer[Xml.Node]
    private val text      = new java.lang.StringBuilder

    // The parser can split text, around references in particular, but it's expected to be in a
    // single node, see Xml.text
    private def flushText(): Unit =
      if (text.length > 0) {
        children0 += new TextNode(text.toString)
        text.setLength(0)
      }

    def addText(ch: Array[Char], start: Int, length: Int): Unit =
      text.append(ch, start, length)
    def addChild(node: Xml.Node): Unit = {
      flushText()
      children0 += node
    }
    def children(): List[Xml.Node] = {
      flushText()
      children0.toList
    }
  }

  private final class ElementNode(
    val label: String,
    val attributes: Seq[(String, String, String)],
    val children: Seq[Xml.Node]
  ) extends Xml.Node {
    def isText           = false
    def isElement        = true
    lazy val textContent = children.map(_.textContent).mkString

    override def toString: String = {
      val attributes0 = attributes.map { case (_, k, v) => s""" $k="${escape(v)}"""" }.mkString
      if (children.isEmpty) s"<$label$attributes0/>"
      else children.mkString(s"<$label$attributes0>", "", s"</$label>")
    }
  }

  private final class TextNode(val textContent: String) extends Xml.Node {
    def label      = "#PCDATA"
    def attributes = Nil
    def children   = Nil
    def isText     = true
    def isElement  = false

    override def toString: String = escape(textContent)
  }

  private def escape(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
