package coursier.cli.internal

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.charset.Charset

import scala.annotation.tailrec

object LineReader {

  /** Reads a line, without its line separator
    *
    * Nothing is read past it, so that this can be called several times on the same input stream,
    * unlike `java.util.Scanner`, that also isn't available on Scala Native.
    */
  def readLine(is: InputStream): String = {
    val baos = new ByteArrayOutputStream
    @tailrec
    def loop(): Unit =
      is.read() match {
        case -1 =>
          if (baos.size() == 0)
            throw new NoSuchElementException("No line found")
        case '\n' =>
        case b =>
          baos.write(b)
          loop()
      }
    loop()
    new String(baos.toByteArray, Charset.defaultCharset()).stripSuffix("\r")
  }
}
