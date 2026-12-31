package coursier.cache.internal

import java.io.Writer

object Terminal {

  implicit class Ansi(val output: Writer) extends AnyVal {
    private def control(n: Int, c: Char): Unit =
      output.write("\u001b[" + n + c)

    /** Moves up `n` squares */
    def up(n: Int): Unit = if (n > 0) control(n, 'A')

    /** Moves down `n` squares */
    def down(n: Int): Unit = if (n > 0) control(n, 'B')

    /** Moves left `n` squares */
    def left(n: Int): Unit = if (n > 0) control(n, 'D')

    /** Clears the current line, from the cursor to its end (0), its start (1), or entirely (2) */
    def clearLine(n: Int): Unit = control(n, 'K')
  }
}
