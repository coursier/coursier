package coursier.core.compatibility

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import coursier.util.{SaxHandler, Xml}
import utest._

object XmlParserTests extends TestSuite {

  private def events(input: String): String = {
    val b = new StringBuilder
    xmlParseSax(
      input,
      new SaxHandler {
        def startElement(tagName: String): Unit = b ++= s"<$tagName>"
        def characters(ch: Array[Char], start: Int, length: Int): Unit =
          b.appendAll(ch, start, length)
        def endElement(tagName: String): Unit = b ++= s"</$tagName>"
      }
    )
    b.result()
  }

  private def dom(input: String): Xml.Node =
    xmlParseDom(input).fold(err => throw new Exception(err), identity)

  private def rejected(input: String): Unit = {
    assertThrows[XmlParseException](events(input))
    ()
  }

  val tests = Tests {
    test("elements and text") {
      val res = events(
        """<?xml version="1.0" encoding="UTF-8"?>
          |<!-- a <comment> -->
          |<a x="1"><b y = 'z>'/>t1<!-- c --><?pi foo?>t2<![CDATA[<raw>&amp;]]></a >
          |""".stripMargin
      )
      assert(res == "<a><b></b>t1t2<raw>&amp;</a>")
    }
    test("no references in CDATA sections") {
      assert(events("<a>&copy;<![CDATA[&copy;&nbsp;]]></a>") == "<a>\u00a9&copy;&nbsp;</a>")
    }
    test("CDATA markers in comments and processing instructions") {
      assert(events("<a><!-- <![CDATA[ -->&copy;</a>") == "<a>\u00a9</a>")
      assert(events("<a><?pi <![CDATA[ ?>&copy;</a>") == "<a>\u00a9</a>")
      assert(events("<a><![CDATA[<!--]]>&copy;</a>") == "<a><!--\u00a9</a>")
    }
    test("byte order mark") {
      assert(events("\ufeff<?xml version=\"1.0\"?><a/>") == "<a></a>")
    }
    test("declared encodings are ignored") {
      // the input was decoded already
      val res = events("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?><a>\u00e9</a>")
      assert(res == "<a>\u00e9</a>")
    }
    test("line endings") {
      assert(events("<a>1\r\n2\r3\n4</a>") == "<a>1\n2\n3\n4</a>")
    }
    test("references") {
      val res = events("<a>&lt;&gt;&amp;&quot;&apos;&#65;&#x42;&#x1F600;&eacute;&nbsp;|</a>")
      assert(res == "<a><>&\"'AB\ud83d\ude00\u00e9\u00a0|</a>")
    }
    test("DTD") {
      test("undefined entities are ignored") {
        val res = events("""<!DOCTYPE a SYSTEM "http://127.0.0.1:1/a.dtd"><a>1&foo;2&copy;</a>""")
        assert(res == "<a>12\u00a9</a>")
      }
      test("internal entities") {
        val res = events(
          """<!DOCTYPE a [
            |  <!-- ]> -->
            |  <!ELEMENT a (#PCDATA)>
            |  <!ENTITY foo "Foo">
            |  <!ENTITY foo "Other">
            |  <!ENTITY nested "&foo;&foo;">
            |  <!ENTITY ext SYSTEM "file:///etc/passwd">
            |  <!ENTITY % param SYSTEM "file:///etc/passwd">
            |  %param;
            |]>
            |<a>&foo;|&nested;|&ext;</a>""".stripMargin
        )
        assert(res == "<a>Foo|FooFoo|</a>")
      }
      test("markup in literals") {
        for (literal <- Seq("\"<?\"", "'<!--'", "'<![CDATA['", "'\">'", "\"'<?\"")) {
          val res = events(s"<!DOCTYPE a [<!ENTITY unused $literal>]><a b='\"'>&copy;'</a>")
          assert(res == "<a>\u00a9'</a>")
        }
        val res = events("<!DOCTYPE a SYSTEM '<?' [<!-- ' --><?pi ' ?>]><a>&copy;</a>")
        assert(res == "<a>\u00a9</a>")
      }
      test("external entities are not read") {
        val file = Files.createTempFile("coursier-xml-parser-tests", ".txt")
        try {
          Files.write(file, "<b>secret</b>".getBytes(StandardCharsets.UTF_8))
          val uri = file.toUri.toASCIIString
          for (systemId <- Seq(uri, file.toString)) {
            val general =
              s"""<!DOCTYPE a [<!ENTITY ext SYSTEM "$systemId">]><a b="&ext;">1&ext;2</a>"""
            assert(events(general) == "<a>12</a>")
            val parameter =
              s"""<!DOCTYPE a [<!ENTITY % ext SYSTEM "$systemId"> %ext;]><a>12</a>"""
            assert(events(parameter) == "<a>12</a>")
            assert(events(s"""<!DOCTYPE a SYSTEM "$systemId"><a>12</a>""") == "<a>12</a>")
          }
        }
        finally Files.deleteIfExists(file)
      }
      test("exponential entities") {
        val entities = (1 to 9).map { i =>
          s"""<!ENTITY e$i "${s"&e${i - 1};" * 10}">"""
        }
        rejected(
          s"""<!DOCTYPE a [<!ENTITY e0 "0123456789">${entities.mkString}]><a>&e9;</a>"""
        )
      }
      test("rejected in DOM mode") {
        assert(xmlParseDom("<!DOCTYPE a><a/>").isLeft)
      }
    }
    test("malformed documents") {
      test - rejected("")
      test - rejected("   ")
      test - rejected("foo")
      test - rejected("<a>")
      test - rejected("<a></b>")
      test - rejected("<a><b></a></b>")
      test - rejected("<a/><b/>")
      test - rejected("<a/>foo")
      test - rejected("</a>")
      test - rejected("<a>&foo;</a>")
      test - rejected("<a>& b</a>")
      test - rejected("<a>&#0;</a>")
      test - rejected("<a>&#x110000;</a>")
      test - rejected("<a>\u0001</a>")
      test - rejected("<a b=c/>")
      test - rejected("<a b='1' b='2'/>")
      test - rejected("<a b='1'c='2'/>")
      test - rejected("<a b='<'/>")
      test - rejected("<a b='1'")
      test - rejected("<a><!-- </a>")
      test - rejected("<a><![CDATA[ </a>")
      test - rejected("<a><!-- b -- c --></a>")
      test - rejected("<a><!-- \u0001 --></a>")
      test - rejected("<?xml encoding='UTF-8'?><a/>")
      test - rejected(" <?xml version='1.0'?><a/>")
    }
    test("exceptions of handlers") {
      val handler = new SaxHandler {
        def startElement(tagName: String): Unit =
          if (tagName == "b") throw new NoSuchElementException(tagName)
        def characters(ch: Array[Char], start: Int, length: Int): Unit = ()
        def endElement(tagName: String): Unit = sys.error("Should not be called")
      }
      val err = assertThrows[NoSuchElementException] {
        xmlParseSax("<a><b/><c/></a>", handler)
      }
      assert(err.getMessage == "b")
      // later parsings aren't affected
      assert(events("<a/>") == "<a></a>")
    }
    test("error position") {
      val err = assertThrows[XmlParseException](events("<a>\n  <b></c>\n</a>"))
      assert(err.line == 2)
    }
    test("DOM") {
      val node = dom(
        """<m:root xmlns:m="urn:main" xmlns:e="urn:extra" version="1" e:attr="a&amp;b&amp;#38;
          |c">
          |  <m:child>foo <b>bar</b></m:child>
          |  <e:other xmlns:e="urn:inner" e:x="y"/>
          |</m:root>""".stripMargin
      )
      assert(node.isElement, !node.isText)
      assert(node.label == "root")
      assert(node.attributes == Seq(("", "version", "1"), ("urn:extra", "attr", "a&b&#38; c")))
      val children = node.children.filter(_.isElement)
      assert(children.map(_.label) == Seq("child", "other"))
      assert(children.head.textContent == "foo bar")
      assert(children(1).attributes == Seq(("urn:inner", "x", "y")))
      assert(Xml.text(node, "child", "Child") == Right("foo "))
    }
    test("names, attributes, and namespace declarations") {
      val b = new StringBuilder
      val handler = new XmlParser.Handler {
        def startElement(name: String, attributes: List[(String, String)]): Unit =
          b ++= attributes.map { case (k, v) => s" $k=[$v]" }.mkString(s"<$name", "", ">")
        def characters(ch: Array[Char], start: Int, length: Int): Unit = ()
        def endElement(name: String): Unit                             = b ++= s"</$name>"
      }
      val input =
        """<a xmlns="urn:a" z="" xmlns:p="urn:p&amp;" p:x="é&lt;" y='"'><p:b xmlns=""/>""" +
          """<undeclared:c undeclared:d="1"/></a>"""
      new XmlParser(input, handler, allowDoctype = false).parse()
      val expected =
        "<a xmlns=[urn:a] xmlns:p=[urn:p&] z=[] p:x=[\u00e9<] y=[\"]><p:b xmlns=[]></p:b>" +
          "<undeclared:c undeclared:d=[1]></undeclared:c></a>"
      val res = b.result()
      assert(res == expected)
    }
    test("text with references is in a single node") {
      val node = dom("<a><b>1.0&#45;RC1&amp;&copy;</b><c>1<d/>2&lt;</c></a>")
      assert(Xml.text(node, "b", "B") == Right("1.0-RC1&\u00a9"))
      val children = node.children(1).children.map(_.textContent)
      assert(children == Seq("1", "", "2<"))
    }
    test("deep nesting") {
      // libxml2 accepts at most 2048 levels
      val n   = 1000
      val res = xmlParseDom("<a>" * n + "</a>" * n)
      assert(res.isRight)
    }
  }
}
