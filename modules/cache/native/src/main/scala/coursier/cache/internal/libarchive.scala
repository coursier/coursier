package coursier.cache.internal

import scala.scalanative.unsafe._

/** Minimal bindings for [libarchive](https://www.libarchive.org), enough for [[ArchiveReader]]
  *
  * The constants [[ArchiveReader]] has come from `archive.h` and `archive_entry.h`.
  */
@extern
@link("archive")
private[internal] object libarchive {

  type Archive      = Ptr[Byte]
  type Entry        = Ptr[Byte]
  type ReadCallback = CFuncPtr3[Archive, Ptr[Byte], Ptr[Ptr[Byte]], CSSize]

  def archive_read_new(): Archive                     = extern
  def archive_read_free(archive: Archive): CInt       = extern
  def archive_error_string(archive: Archive): CString = extern
  def archive_errno(archive: Archive): CInt           = extern
  def archive_format_name(archive: Archive): CString  = extern

  def archive_read_support_format_ar(archive: Archive): CInt           = extern
  def archive_read_support_format_empty(archive: Archive): CInt        = extern
  def archive_read_support_format_raw(archive: Archive): CInt          = extern
  def archive_read_support_format_tar(archive: Archive): CInt          = extern
  def archive_read_support_format_zip_seekable(archive: Archive): CInt = extern
  def archive_read_set_format_option(
    archive: Archive,
    module: CString,
    option: CString,
    value: CString
  ): CInt = extern
  def archive_read_append_filter(archive: Archive, code: CInt): CInt = extern

  def archive_read_open(
    archive: Archive,
    clientData: Ptr[Byte],
    openCallback: Ptr[Byte],
    readCallback: ReadCallback,
    closeCallback: Ptr[Byte]
  ): CInt = extern
  def archive_read_open_filename(archive: Archive, path: CString, blockSize: CSize): CInt = extern
  def archive_read_open_filename_w(
    archive: Archive,
    path: Ptr[CChar16],
    blockSize: CSize
  ): CInt = extern
  def archive_read_open_memory(archive: Archive, buffer: Ptr[Byte], size: CSize): CInt = extern

  def archive_read_next_header(archive: Archive, entry: Ptr[Entry]): CInt         = extern
  def archive_read_data(archive: Archive, buffer: Ptr[Byte], size: CSize): CSSize = extern

  def archive_entry_pathname(entry: Entry): CString        = extern
  def archive_entry_pathname_w(entry: Entry): Ptr[CChar16] = extern
  def archive_entry_symlink(entry: Entry): CString         = extern
  def archive_entry_symlink_w(entry: Entry): Ptr[CChar16]  = extern
  def archive_entry_hardlink(entry: Entry): CString        = extern
  def archive_entry_hardlink_w(entry: Entry): Ptr[CChar16] = extern
  // these two return a mode_t, that has 16 bits on some platforms: the higher ones are irrelevant
  def archive_entry_filetype(entry: Entry): CUnsignedInt = extern
  def archive_entry_perm(entry: Entry): CUnsignedInt     = extern
  def archive_entry_size(entry: Entry): CLongLong        = extern
  def archive_entry_size_is_set(entry: Entry): CInt      = extern
  // a time_t, that has 64 bits on all the platforms we support
  def archive_entry_mtime(entry: Entry): CLongLong   = extern
  def archive_entry_mtime_nsec(entry: Entry): CLong  = extern
  def archive_entry_mtime_is_set(entry: Entry): CInt = extern
}
