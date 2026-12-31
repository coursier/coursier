package coursier.cache.internal

import coursier.cache.UnArchiver
import coursier.util.EnvEntry

import java.io.{File, FilterInputStream, InputStream}

/** Limits on the total size and number of entries written when extracting an archive
  *
  * Guards against archive bombs, small archives that expand to huge sizes or numbers of files.
  * Limits that are zero or negative are ignored.
  */
private[cache] final class ExtractionLimits(archive: File, maxSize: Long, maxEntries: Long) {
  private var size    = 0L
  private var entries = 0L

  private def fail(what: String, limit: Long, entry: EnvEntry): Nothing =
    throw new UnArchiver.ExtractionLimitException(
      ArchiveLimits.exceededMessage(s"Extracting $archive", what, limit, entry)
    )

  /** To be called before each entry is extracted */
  def newEntry(): Unit = {
    entries += 1
    if (maxEntries > 0 && entries > maxEntries)
      fail("number of entries", maxEntries, ArchiveLimits.maxEntriesEntry)
  }

  /** Wraps a stream of extracted content, so that it fails if the size limit is exceeded */
  def limit(is: InputStream): InputStream =
    new FilterInputStream(is) {
      private def count(read: Long): Unit =
        if (read > 0) {
          size += read
          if (maxSize > 0 && size > maxSize)
            fail("extracted size", maxSize, ArchiveLimits.maxSizeEntry)
        }
      override def read(): Int = {
        val b = super.read()
        if (b >= 0) count(1L)
        b
      }
      override def read(b: Array[Byte], off: Int, len: Int): Int = {
        val read = super.read(b, off, len)
        count(read)
        read
      }
    }
}
