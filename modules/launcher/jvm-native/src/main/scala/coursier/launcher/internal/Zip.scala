package coursier.launcher.internal

import java.util.zip.{CRC32, ZipEntry}

import coursier.launcher.internal.zip.ZipFile

import scala.jdk.CollectionConverters._

private[coursier] object Zip {

  def zipEntries(zipFile: ZipFile): Iterator[(ZipEntry, Array[Byte])] =
    zipFile.entries().asScala.map { ent =>
      val data = FileUtil.readFully(zipFile.getInputStream(ent))

      // Doing this like above just in case
      ent.setCompressedSize(-1L)

      // Not known on Scala Native, and required to write stored entries
      if (ent.getCrc < 0L) {
        val crc = new CRC32
        crc.update(data)
        ent.setCrc(crc.getValue)
      }

      (ent, data)
    }

}
