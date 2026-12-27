package coursier.cache

import org.apache.commons.compress.archivers.ar.{ArArchiveEntry, ArArchiveOutputStream}
import org.apache.commons.compress.archivers.tar.{
  TarArchiveEntry,
  TarArchiveOutputStream,
  TarConstants
}
import org.apache.commons.compress.archivers.zip.{ZipArchiveEntry, ZipArchiveOutputStream}
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream

import java.io.{ByteArrayOutputStream, OutputStream}
import java.nio.charset.StandardCharsets

import scala.util.Using

/** Writes archives, with commons-compress */
object TestArchives {

  def supportsAllCompressions = true

  private def bytes(f: OutputStream => Unit): Array[Byte] = {
    val baos = new ByteArrayOutputStream
    f(baos)
    baos.toByteArray
  }

  private def compressed(wrap: OutputStream => OutputStream)(content: Array[Byte]): Array[Byte] =
    bytes(os => Using.resource(wrap(os))(_.write(content)))

  def bzip2: Option[Array[Byte] => Array[Byte]] =
    Some(compressed(new BZip2CompressorOutputStream(_)) _)
  def zstd: Option[Array[Byte] => Array[Byte]] =
    Some(compressed(new ZstdCompressorOutputStream(_)) _)
  def xz: Option[Array[Byte] => Array[Byte]] =
    Some(compressed(new XZCompressorOutputStream(_)) _)

  def tar(entries: Seq[TestEntry]): Array[Byte] =
    bytes { os =>
      Using.resource(new TarArchiveOutputStream(os)) { tos =>
        for (e <- entries) {
          val entry =
            if (e.isSymbolicLink) {
              val entry0 = new TarArchiveEntry(e.name, TarConstants.LF_SYMLINK)
              entry0.setLinkName(new String(e.content, StandardCharsets.UTF_8))
              entry0
            }
            else {
              val entry0 = new TarArchiveEntry(e.name, true)
              entry0.setSize(e.content.length)
              entry0
            }
          e.mode.foreach(entry.setMode(_))
          tos.putArchiveEntry(entry)
          if (!e.isSymbolicLink)
            tos.write(e.content)
          tos.closeArchiveEntry()
        }
      }
    }

  def zip(entries: Seq[TestEntry]): Array[Byte] =
    bytes { os =>
      Using.resource(new ZipArchiveOutputStream(os)) { zos =>
        for (e <- entries) {
          val entry = new ZipArchiveEntry(e.name)
          if (e.isSymbolicLink)
            entry.setUnixMode(0x8000 | 0x2000 | 0x1ff) // S_IFLNK | 0777
          else
            e.mode.foreach(entry.setUnixMode(_))
          zos.putArchiveEntry(entry)
          zos.write(e.content)
          zos.closeArchiveEntry()
        }
      }
    }

  def ar(entries: Seq[TestEntry]): Array[Byte] =
    bytes { os =>
      Using.resource(new ArArchiveOutputStream(os)) { aos =>
        for (e <- entries) {
          aos.putArchiveEntry(new ArArchiveEntry(e.name, e.content.length.toLong))
          aos.write(e.content)
          aos.closeArchiveEntry()
        }
      }
    }
}
