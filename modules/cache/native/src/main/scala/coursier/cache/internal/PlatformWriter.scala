package coursier.cache.internal

import java.io.Writer

private[cache] object PlatformWriter {

  /** Allows several threads to write to `out`
    *
    * The writers of the JDK already do, but those of Scala Native don't lock anything.
    */
  def threadSafe(out: Writer): Writer =
    new SynchronizedWriter(out)

  private final class SynchronizedWriter(underlying: Writer) extends Writer {
    override def write(str: String): Unit =
      synchronized(underlying.write(str))
    override def write(str: String, off: Int, len: Int): Unit =
      synchronized(underlying.write(str, off, len))
    def write(cbuf: Array[Char], off: Int, len: Int): Unit =
      synchronized(underlying.write(cbuf, off, len))
    def flush(): Unit =
      synchronized(underlying.flush())
    def close(): Unit =
      synchronized(underlying.close())
  }
}
