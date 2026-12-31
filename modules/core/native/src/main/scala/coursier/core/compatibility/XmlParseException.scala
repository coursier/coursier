package coursier.core.compatibility

final class XmlParseException(message: String, val line: Int, val column: Int)
    extends Exception(s"$message (line $line, column $column)")
