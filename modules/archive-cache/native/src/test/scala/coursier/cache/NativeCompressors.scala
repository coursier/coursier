package coursier.cache

import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** One-shot compression with libarchive, that the decompression being tested uses too */
object NativeCompressors {

  def bzip2(content: Array[Byte]): Array[Byte] =
    compress(content)(libarchive.archive_write_add_filter_bzip2)
  def xz(content: Array[Byte]): Array[Byte] =
    compress(content)(libarchive.archive_write_add_filter_xz)
  def zstd(content: Array[Byte]): Array[Byte] =
    compress(content)(libarchive.archive_write_add_filter_zstd)

  private def compress(content: Array[Byte])(addFilter: Ptr[Byte] => CInt): Array[Byte] = {
    import libarchive._
    val output  = new Array[Byte](content.length + content.length / 10 + 4096)
    val length  = stackalloc[CSize]()
    val archive = archive_write_new()
    val entry   = archive_entry_new()
    def check(res: CInt): Unit =
      if (res != 0)
        sys.error(s"Compression failed: ${fromCString(archive_error_string(archive))}")
    try {
      check(archive_write_set_format_raw(archive))
      check(addFilter(archive))
      check(archive_write_open_memory(archive, output.at(0), output.length.toCSize, length))
      archive_entry_set_filetype(entry, 0x8000.toUInt) // regular file
      check(archive_write_header(archive, entry))
      if (content.nonEmpty) {
        val written = archive_write_data(archive, content.at(0), content.length.toCSize)
        assert(written.toInt == content.length)
      }
      check(archive_write_close(archive))
    }
    finally {
      archive_entry_free(entry)
      archive_write_free(archive)
    }
    output.take((!length).toInt)
  }

  @link("archive")
  @extern
  private object libarchive {
    def archive_error_string(archive: Ptr[Byte]): CString        = extern
    def archive_write_new(): Ptr[Byte]                           = extern
    def archive_write_free(archive: Ptr[Byte]): CInt             = extern
    def archive_write_set_format_raw(archive: Ptr[Byte]): CInt   = extern
    def archive_write_add_filter_bzip2(archive: Ptr[Byte]): CInt = extern
    def archive_write_add_filter_xz(archive: Ptr[Byte]): CInt    = extern
    def archive_write_add_filter_zstd(archive: Ptr[Byte]): CInt  = extern
    def archive_write_open_memory(
      archive: Ptr[Byte],
      buffer: Ptr[Byte],
      bufferSize: CSize,
      used: Ptr[CSize]
    ): CInt = extern
    def archive_write_header(archive: Ptr[Byte], entry: Ptr[Byte]): CInt               = extern
    def archive_write_data(archive: Ptr[Byte], buffer: Ptr[Byte], size: CSize): CSSize = extern
    def archive_write_close(archive: Ptr[Byte]): CInt                                  = extern
    def archive_entry_new(): Ptr[Byte]                                                 = extern
    def archive_entry_free(entry: Ptr[Byte]): Unit                                     = extern
    def archive_entry_set_filetype(entry: Ptr[Byte], fileType: CUnsignedInt): Unit     = extern
  }
}
