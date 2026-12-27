package coursier.core.compatibility

import java.nio.charset.StandardCharsets

import scala.scalanative.libc.string.memcpy
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Parses XML with libxml2, as Scala Native has no `javax.xml`
  *
  * Nothing external is ever read: neither DTDs nor entities.
  *
  * On top of the entities of the XML specification, the HTML ones listed in [[Entities]] are always
  * accepted, like on the JVM. Unlike on the JVM, they are left as is in CDATA sections, where
  * references aren't supposed to be substituted.
  */
private[compatibility] final class XmlParser(
  input: String,
  private val handler: XmlParser.Handler,
  allowDoctype: Boolean
) {

  import XmlParser._

  private var context: Ptr[Byte] = null

  // Exceptions can't go through the C code calling us: keep the first one until the end
  private var failure: Throwable = null

  private var buffer = new Array[Char](1024)

  private def fail(ex: Throwable): Unit =
    if (failure == null) {
      failure = ex
      xml2.xmlStopParser(context)
    }

  private def guarded(f: => Unit): Unit =
    if (failure == null)
      try f
      catch {
        case ex: Throwable => fail(ex)
      }

  private def onDoctype(name: CString, externalId: CString, systemId: CString): Unit =
    if (allowDoctype)
      xml2.xmlSAX2InternalSubset(context, name, externalId, systemId)
    else
      fail(new XmlParseException("DOCTYPE is not allowed", xml2.xmlSAX2GetLineNumber(context), 1))

  // libxml2 would read external entities when substituting them: make these empty
  private def onEntityDeclaration(
    name: CString,
    tpe: Int,
    publicId: CString,
    systemId: CString,
    content: CString
  ): Unit =
    if (tpe == externalGeneralEntity)
      xml2.xmlSAX2EntityDecl(context, name, internalGeneralEntity, null, null, c"")
    else if (tpe == externalParameterEntity)
      xml2.xmlSAX2EntityDecl(context, name, internalParameterEntity, null, null, c"")
    else
      xml2.xmlSAX2EntityDecl(context, name, tpe, publicId, systemId, content)

  private def onStartElement(
    localName: CString,
    prefix: CString,
    namespaceCount: Int,
    namespaces: Ptr[CString],
    attributeCount: Int,
    attributes: Ptr[CString]
  ): Unit = {
    // prefix (null for the default namespace) and URI
    val declarations = (0 until namespaceCount).map(i => namespaces + 2 * i).map { namespace =>
      val name = if (namespace(0) == null) "xmlns" else s"xmlns:${fromUtf8(namespace(0))}"
      (name, if (namespace(1) == null) "" else fromUtf8(namespace(1)))
    }
    // local name, prefix, URI, and the start and the end of the value
    val actualAttributes = (0 until attributeCount).map(i => attributes + 5 * i).map { attribute =>
      val length = (attribute(4) - attribute(3)).toInt
      (qualifiedName(attribute(0), attribute(1)), decode(attribute(3), length))
    }
    handler.startElement(
      qualifiedName(localName, prefix),
      (declarations ++ actualAttributes).toList
    )
  }

  private def onCharacters(ch: Ptr[Byte], length: Int): Unit = {
    if (buffer.length < length)
      buffer = new Array[Char](math.max(length, buffer.length * 2))
    var i = 0
    while (i < length && ch(i) >= 0) {
      buffer(i) = ch(i).toChar
      i += 1
    }
    if (i == length)
      handler.characters(buffer, 0, length)
    else {
      // not only ASCII
      val chars = decode(ch, length).toCharArray
      handler.characters(chars, 0, chars.length)
    }
  }

  private def onError(error: Ptr[Error]): Unit =
    if (error._4 >= errorLevelFatal)
      fail(
        new XmlParseException(
          if (error._3 == null) s"libxml2 error ${error._2}" else fromUtf8(error._3).trim,
          error._6,
          error._11
        )
      )

  def parse(): Unit = {
    val content = withoutHtmlEntities(input.stripPrefix("\ufeff")).getBytes(StandardCharsets.UTF_8)
    if (content.isEmpty)
      throw new XmlParseException("Document is empty", 1, 1)

    xml2.xmlInitParser()
    context = xml2.xmlNewParserCtxt()
    if (context == null)
      throw new OutOfMemoryError("Cannot create a libxml2 parser")

    val previous = current.get()
    current.set(this)
    try {
      setCallbacks(context)
      // only has the DTD, as we don't create nodes
      val document = xml2.xmlCtxtReadMemory(
        context,
        content.at(0),
        content.length,
        null,
        c"UTF-8",
        // DTDs can only follow such a string
        if (input.contains("<!DOCTYPE")) options else options | hugeOption
      )
      if (document != null)
        xml2.xmlFreeDoc(document)
      if (failure != null)
        throw failure
      if (document == null)
        throw new XmlParseException("Malformed document", xml2.xmlSAX2GetLineNumber(context), 1)
    }
    finally {
      if (previous == null) current.remove()
      else current.set(previous)
      xml2.xmlFreeParserCtxt(context)
    }
  }
}

private[compatibility] object XmlParser {

  trait Handler {

    /** @param attributes
      *   qualified name / value, namespace declarations included
      */
    def startElement(name: String, attributes: List[(String, String)]): Unit
    def characters(ch: Array[Char], start: Int, length: Int): Unit
    def endElement(name: String): Unit
  }

  // The parser running on the current thread, callbacks can't capture anything
  private val current = new ThreadLocal[XmlParser]

  // Beginning of xmlError: domain, code, message, level, file, line, 3 strings, 2 integers, the
  // last one being the column
  private type Error =
    CStruct11[CInt, CInt, CString, CInt, CString, CInt, CString, CString, CString, CInt, CInt]
  private def errorLevelFatal = 3

  // XML_PARSE_NOENT (substitute entities, else ampersands are escaped again in attributes),
  // XML_PARSE_NONET (never access the network)
  private def options = (1 << 1) | (1 << 11)

  // XML_PARSE_HUGE, that allows nesting deeper than 256 elements. It also disables the protection
  // against exponential entities in some versions of libxml2 (2.9.13 at least, macOS ships a 2.9.x
  // too), so it mustn't be used for documents that can declare entities.
  private def hugeOption = 1 << 19

  // values of xmlEntityType
  private def internalGeneralEntity   = 1
  private def externalGeneralEntity   = 2
  private def internalParameterEntity = 4
  private def externalParameterEntity = 5

  private def decode(s: Ptr[Byte], length: Int): String = {
    val bytes = new Array[Byte](length)
    if (length > 0)
      memcpy(bytes.at(0), s, length.toCSize)
    new String(bytes, StandardCharsets.UTF_8)
  }
  private def fromUtf8(s: CString): String =
    fromCString(s, StandardCharsets.UTF_8)
  private def qualifiedName(localName: CString, prefix: CString): String =
    if (prefix == null) fromUtf8(localName)
    else s"${fromUtf8(prefix)}:${fromUtf8(localName)}"

  // CDATA sections, comments, and processing instructions
  private val verbatimSections = Seq(
    "<![CDATA[" -> "]]>",
    "<!--"      -> "-->",
    "<?"        -> "?>"
  )

  /** Replaces references to HTML entities by character references, but for those in CDATA sections
    * (nor in comments and processing instructions, that we ignore)
    */
  private def withoutHtmlEntities(s: String): String =
    if (s.indexOf('&') < 0) s
    else {
      val b      = new java.lang.StringBuilder(s.length)
      var copied = 0
      var idx    = 0
      // Whether we're in a DTD declaration, and the quote its current literal started with, if any:
      // there's no markup in those literals
      var inDeclaration = false
      var quoteOpt      = Option.empty[Char]
      while (idx < s.length)
        s.charAt(idx) match {
          case '<' if quoteOpt.isEmpty =>
            idx = verbatimSections.find { case (start, _) => s.startsWith(start, idx) } match {
              case Some((start, end)) =>
                val endIdx = s.indexOf(end, idx + start.length)
                if (endIdx < 0) s.length else endIdx + end.length
              case None =>
                inDeclaration = s.startsWith("<!", idx)
                idx + 1
            }
          case c @ ('"' | '\'') if inDeclaration =>
            if (quoteOpt.isEmpty) quoteOpt = Some(c)
            else if (quoteOpt.contains(c)) quoteOpt = None
            idx += 1
          // '[' is for the declarations in the DOCTYPE one
          case '>' | '[' if quoteOpt.isEmpty =>
            inDeclaration = false
            idx += 1
          case '&' =>
            val end = s.indexOf(';', idx)
            // same maximum length as on the JVM
            if (end >= 0 && end - idx <= 11) {
              val reference   = s.substring(idx, end + 1)
              val replacement = Entities.mapFast(reference)
              if (replacement != null && replacement != reference) {
                b.append(s, copied, idx).append(replacement)
                copied = end + 1
              }
            }
            idx += 1
          case _ =>
            idx += 1
        }
      if (copied == 0) s
      else b.append(s, copied, s.length).toString
    }

  private val onDoctype: CFuncPtr4[Ptr[Byte], CString, CString, CString, Unit] =
    (_: Ptr[Byte], name: CString, externalId: CString, systemId: CString) => {
      val parser = current.get()
      parser.guarded(parser.onDoctype(name, externalId, systemId))
    }
  private val onEntityDeclaration
    : CFuncPtr6[Ptr[Byte], CString, CInt, CString, CString, CString, Unit] =
    (
      _: Ptr[Byte],
      name: CString,
      tpe: CInt,
      publicId: CString,
      systemId: CString,
      content: CString
    ) => {
      val parser = current.get()
      parser.guarded(parser.onEntityDeclaration(name, tpe, publicId, systemId, content))
    }
  private val onStartElement: CFuncPtr9[
    Ptr[Byte],
    CString,
    CString,
    CString,
    CInt,
    Ptr[CString],
    CInt,
    CInt,
    Ptr[CString],
    Unit
  ] =
    (
      _: Ptr[Byte],
      localName: CString,
      prefix: CString,
      _: CString, // URI
      namespaceCount: CInt,
      namespaces: Ptr[CString],
      attributeCount: CInt,
      _: CInt, // how many attributes have their default value
      attributes: Ptr[CString]
    ) => {
      val parser = current.get()
      parser.guarded {
        parser.onStartElement(
          localName,
          prefix,
          namespaceCount,
          namespaces,
          attributeCount,
          attributes
        )
      }
    }
  private val onEndElement: CFuncPtr4[Ptr[Byte], CString, CString, CString, Unit] =
    (_: Ptr[Byte], localName: CString, prefix: CString, _: CString) => {
      val parser = current.get()
      parser.guarded(parser.handler.endElement(qualifiedName(localName, prefix)))
    }
  private val onCharacters: CFuncPtr3[Ptr[Byte], Ptr[Byte], CInt, Unit] =
    (_: Ptr[Byte], ch: Ptr[Byte], length: CInt) => {
      val parser = current.get()
      parser.guarded(parser.onCharacters(ch, length))
    }
  private val onError: CFuncPtr2[Ptr[Byte], Ptr[Error], Unit] =
    (_: Ptr[Byte], error: Ptr[Error]) => {
      val parser = current.get()
      parser.guarded(parser.onError(error))
    }
  // xmlParserInput* resolveEntity(ctx, publicId, systemId)
  private val resolveNothing: CFuncPtr3[Ptr[Byte], CString, CString, Ptr[Byte]] =
    (_: Ptr[Byte], _: CString, _: CString) => null

  /** Sets fields of the xmlSAXHandler of `context`, an array of pointers in practice */
  private def setCallbacks(context: Ptr[Byte]): Unit = {
    // the first field of xmlParserCtxt, that starts with default callbacks
    val sax = !context.asInstanceOf[Ptr[Ptr[CVoidPtr]]]

    sax(0) = CFuncPtr.toPtr(onDoctype)
    sax(4) = CFuncPtr.toPtr(resolveNothing)
    sax(6) = CFuncPtr.toPtr(onEntityDeclaration)
    // other DTD declarations
    for (i <- 7 to 10) sax(i) = null
    // the callbacks without namespaces: some builds of libxml2, like the Debian ones, never call them
    sax(14) = null
    sax(15) = null
    sax(16) = null // reference
    sax(17) = CFuncPtr.toPtr(onCharacters)
    sax(18) = CFuncPtr.toPtr(onCharacters) // ignorable white spaces
    sax(19) = null                         // processing instructions
    sax(20) = null                         // comments
    for (i <- 21 to 23) sax(i) = null
    sax(25) = CFuncPtr.toPtr(onCharacters) // CDATA
    sax(26) = null                         // external subset
    sax(29) = CFuncPtr.toPtr(onStartElement)
    sax(30) = CFuncPtr.toPtr(onEndElement)
    sax(31) = CFuncPtr.toPtr(onError)
  }

  @link("xml2")
  @extern
  private object xml2 {
    def xmlInitParser(): Unit                       = extern
    def xmlNewParserCtxt(): Ptr[Byte]               = extern
    def xmlFreeParserCtxt(context: Ptr[Byte]): Unit = extern
    def xmlStopParser(context: Ptr[Byte]): Unit     = extern
    def xmlFreeDoc(document: Ptr[Byte]): Unit       = extern
    def xmlCtxtReadMemory(
      context: Ptr[Byte],
      buffer: Ptr[Byte],
      size: CInt,
      url: CString,
      encoding: CString,
      options: CInt
    ): Ptr[Byte] = extern
    def xmlSAX2InternalSubset(
      context: Ptr[Byte],
      name: CString,
      externalId: CString,
      systemId: CString
    ): Unit = extern
    def xmlSAX2EntityDecl(
      context: Ptr[Byte],
      name: CString,
      tpe: CInt,
      publicId: CString,
      systemId: CString,
      content: CString
    ): Unit = extern
    def xmlSAX2GetLineNumber(context: Ptr[Byte]): CInt = extern
  }
}
