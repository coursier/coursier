package coursier.cache.internal.zip

import java.io.{ByteArrayInputStream, Closeable, File, FilterInputStream, InputStream}
import java.nio.charset.StandardCharsets
import java.util.Enumeration
import java.util.zip.ZipEntry

import coursier.cache.internal.{ArchiveEntry, ArchiveReader}

import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** Drop-in replacement for the parts of `java.util.zip.ZipFile` that coursier uses
  *
  * The one of Scala Native can't open files with data before the archive, like coursier launchers,
  * nor empty archives or ZIP64 ones.
  *
  * Entries don't have a CRC, that libarchive checks but doesn't give. It has to be set to write
  * stored entries elsewhere.
  */
private[coursier] final class ZipFile(file: File) extends Closeable {
  import ZipFile._

  // Archives can only be read sequentially: the last cursor that was used is kept, so that reading
  // the content of all entries in order goes through the archive once
  private var idle   = Option.empty[Cursor]
  private val inUse  = new mutable.HashSet[Cursor]
  private var closed = false

  // several ones can have the same name
  private val elements: Vector[Element] = {
    val cursor = new Cursor(file)
    try
      Iterator.continually(cursor.next()).takeWhile(_.nonEmpty).flatten
        .map(entry => new Element(entry, cursor.reader.isStored, cursor.position))
        .toVector
    finally cursor.reader.close()
  }
  // like on the JVM, the last entry wins
  private val elementsByName: Map[String, Element] =
    elements.map(elem => elem.name -> elem).toMap

  /** All the entries, in the order of the archive, including those with the same name */
  def entries(): Enumeration[ZipEntry] =
    elements.iterator.map(_.newZipEntry()).asJavaEnumeration

  /** The entry with that name, or the directory with that name, or null */
  def getEntry(name: String): ZipEntry =
    elementsByName.get(name).orElse(elementsByName.get(name + "/")).map(_.newZipEntry()).orNull

  def getInputStream(entry: ZipEntry): InputStream =
    entry match {
      case entry0: Entry => open(entry0.position)
      case _             => elementsByName.get(entry.getName).map(e => open(e.position)).orNull
    }

  private def open(position: Int): InputStream = synchronized {
    if (closed)
      throw new IllegalStateException("zip file closed")
    val cursor = idle.filter(_.position < position) match {
      case Some(cursor0) =>
        idle = None
        cursor0
      case None =>
        new Cursor(file)
    }
    inUse += cursor
    val is = discardUponError(cursor) {
      var entry = cursor.next()
      while (cursor.position < position)
        entry = cursor.next()
      content {
        entry.getOrElse(throw new IllegalStateException(s"$file changed while being read"))
      }
    }
    new FilterInputStream(is) {
      private var done = false
      override def read(): Int = {
        val b = new Array[Byte](1)
        if (read(b, 0, 1) < 0) -1 else b(0) & 0xff
      }
      override def read(b: Array[Byte], off: Int, len: Int): Int =
        if (done) -1
        else {
          val read = discardUponError(cursor)(super.read(b, off, len))
          if (read < 0)
            close()
          read
        }
      override def close(): Unit =
        if (!done) {
          done = true
          release(cursor)
        }
    }
  }

  private def release(cursor: Cursor): Unit = synchronized {
    if (inUse.remove(cursor)) {
      idle.foreach(_.reader.close())
      idle = Some(cursor)
    }
  }

  // libarchive can't go on reading an archive after most errors
  private def discardUponError[T](cursor: Cursor)(f: => T): T = {
    var success = false
    try {
      val res = f
      success = true
      res
    }
    finally
      if (!success)
        synchronized {
          inUse.remove(cursor)
          cursor.reader.close()
        }
  }

  def getName: String = file.getPath

  def close(): Unit = synchronized {
    closed = true
    (inUse.iterator ++ idle.iterator).foreach(_.reader.close())
    inUse.clear()
    idle = None
  }
}

private[coursier] object ZipFile {

  private final class Cursor(file: File) {
    val reader   = ArchiveReader.zip(file)
    var position = 0
    def next(): Option[ArchiveEntry] = {
      position += 1
      reader.next()
    }
  }

  /** Knows its position in the archive, as several entries can have the same name */
  private final class Entry(entry: ZipEntry, val position: Int) extends ZipEntry(entry)

  private final class Element(entry: ArchiveEntry, stored: Boolean, val position: Int) {
    def name: String = entry.name
    // these are mutable, so users each get their own
    def newZipEntry(): ZipEntry = new Entry(zipEntry(entry, stored, None), position)
  }

  /** What the zip archive has for an entry, that is the target of symbolic links for those */
  def content(entry: ArchiveEntry): InputStream =
    entry.kind match {
      case ArchiveEntry.RegularFile(content) => content()
      case ArchiveEntry.SymbolicLink(target) =>
        new ByteArrayInputStream(target.getBytes(StandardCharsets.UTF_8))
      case _ => new ByteArrayInputStream(Array.emptyByteArray)
    }

  def zipEntry(entry: ArchiveEntry, stored: Boolean, crc: Option[Long]): ZipEntry = {
    val ent = new ZipEntry(entry.name)
    ent.setMethod(if (stored) ZipEntry.STORED else ZipEntry.DEFLATED)
    crc.foreach(ent.setCrc)
    entry.kind match {
      // libarchive says these are empty
      case ArchiveEntry.SymbolicLink(target) =>
        ent.setSize(target.getBytes(StandardCharsets.UTF_8).length)
      case _ => entry.size.foreach(ent.setSize)
    }
    entry.lastModified.foreach(ent.setTime)
    ent
  }
}
