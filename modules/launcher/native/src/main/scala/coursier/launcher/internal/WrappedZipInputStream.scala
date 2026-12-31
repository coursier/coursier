package coursier.launcher.internal

import java.io.{Closeable, InputStream}
import java.util.zip.{CRC32, ZipEntry}

import coursier.cache.internal.ArchiveReader
import coursier.cache.internal.zip.ZipFile

/** Reads all the entries of a zip archive
  *
  * Loads the whole archive in memory: the `java.util.zip.ZipInputStream` of Scala Native can't read
  * some archives, like the ones ProGuard writes.
  */
final class WrappedZipInputStream private (reader: ArchiveReader) extends Closeable {
  def entriesWithData(): Iterator[(ZipEntry, Array[Byte])] =
    Iterator.continually(reader.next()).takeWhile(_.nonEmpty).flatten.map { entry =>
      val stored = reader.isStored
      val data   = FileUtil.readFully(ZipFile.content(entry))
      val crc    = new CRC32
      crc.update(data)
      val ent = ZipFile.zipEntry(entry, stored, Some(crc.getValue()))
      ent.setSize(data.length)
      // see the JVM counterpart of this class
      ent.setCompressedSize(-1L)
      (ent, data)
    }
  def close(): Unit =
    reader.close()
}

object WrappedZipInputStream {
  def create(is: InputStream): WrappedZipInputStream =
    new WrappedZipInputStream(ArchiveReader.zip(FileUtil.readFully(is)))
}
