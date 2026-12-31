package coursier.cache

import coursier.cache.internal.{
  ArchiveLimits,
  ExtractionLimits,
  PlatformUnArchiver,
  SymbolicLinkChecker
}
import coursier.cache.internal.PlatformUnArchiver.ArchiverException
import coursier.exec.Umask

import java.io.{
  BufferedInputStream,
  File,
  FilterInputStream,
  FilterOutputStream,
  IOException,
  InputStream,
  OutputStream
}
import java.nio.file.Files

import scala.jdk.CollectionConverters._
import scala.util.{Failure, Success, Try, Using}
import scala.util.control.NonFatal

trait UnArchiver {
  def extract(archiveType: ArchiveType, archive: File, destDir: File, overwrite: Boolean): Unit
}

object UnArchiver {
  trait OpenStream {
    def inputStream(archiveType: ArchiveType.Compressed, is: InputStream): InputStream
  }

  private final class DefaultUnArchiver(maxSize: Long, maxEntries: Long) extends UnArchiver
      with OpenStream {

    // for binary compatibility
    def this() = this(defaultMaxSize, defaultMaxEntries)

    def extractCompressed(
      archiveType: ArchiveType.Compressed,
      archive: File,
      destDir: File
    ): () => Unit = {
      // TODO Case-insensitive stripSuffix?
      val suffix = archiveType match {
        case ArchiveType.Gzip => ".gz"
        case ArchiveType.Xz   => ".xz"
      }
      val dest = new File(destDir, archive.getName.stripSuffix(suffix))

      () => {
        val limits = new ExtractionLimits(archive, maxSize, maxEntries)
        limits.newEntry()
        Using.resource(Files.newInputStream(archive.toPath)) { fis =>
          val bis = new BufferedInputStream(fis, 64 * 1024)
          Using.resource(inputStream(archiveType, bis)) { decompressed =>
            val is = limits.limit(decompressed)
            Using.resource(Files.newOutputStream(dest.toPath)) { fos =>
              val buf  = Array.ofDim[Byte](16 * 1024)
              var read = -1
              while ({
                read = is.read(buf)
                read >= 0
              })
                if (read > 0)
                  fos.write(buf, 0, read)
            }
          }
        }
      }
    }

    def extract(
      archiveType: ArchiveType,
      archive: File,
      destDir: File,
      overwrite: Boolean
    ): Unit =
      archiveType match {
        case c: ArchiveType.Compressed =>
          val proceed = extractCompressed(c, archive, destDir)
          Files.createDirectories(destDir.toPath)
          proceed()
        case other =>
          Files.createDirectories(destDir.toPath)
          val linkChecker = new SymbolicLinkChecker(destDir.toPath)
          val limits      = new ExtractionLimits(archive, maxSize, maxEntries)
          PlatformUnArchiver.extract(
            other,
            archive,
            destDir,
            limits,
            linkChecker,
            permissionMask
          )
          linkChecker.checkAll()
      }

    def inputStream(archiveType: ArchiveType.Compressed, is: InputStream): InputStream =
      PlatformUnArchiver.decompress(archiveType, is)
  }

  /** Extracts archives like [[DefaultUnArchiver]], apart from tar archives, that are extracted by
    * running the `tar` command (with sudo if `useSudo` is true), so that ownership and permissions
    * are kept
    *
    * Tar archives are decompressed and read by us, and piped to `tar -xf -`, so that the extraction
    * limits apply to them too. For them, the size limit applies to the uncompressed tar stream
    * given to `tar` (headers and padding included), that bounds what `tar` can write whatever the
    * way it parses entries, and the entry limit to the entries we read.
    *
    * `tar` may exit successfully before having read all of its input: bsdtar (the `tar` of macOS)
    * stops reading at the end-of-archive marker, leaving unread the padding up to the end of the
    * last tar record, that we read and copy. Failing to write to `tar` is fine then, its exit code
    * tells whether the extraction succeeded.
    */
  private final class SudoAbleUnArchiver(
    useSudo: Boolean,
    maxSize: Long,
    maxEntries: Long,
    tarCommand: Seq[String]
  ) extends UnArchiver with OpenStream {

    def this(useSudo: Boolean, maxSize: Long, maxEntries: Long) =
      this(useSudo, maxSize, maxEntries, Seq("tar"))

    // for binary compatibility
    def this(useSudo: Boolean) = this(useSudo, priviledgedMaxSize, defaultMaxEntries)

    private def defaultUnArchiver(): DefaultUnArchiver =
      new DefaultUnArchiver(maxSize, maxEntries)

    // Reads the tar stream of archive, and writes it to os as it goes
    private def pipeTar(
      tar: ArchiveType.Tar,
      archive: File,
      limits: ExtractionLimits,
      os: OutputStream
    ): Unit =
      Using.resource(Files.newInputStream(archive.toPath)) { fis =>
        Using.resource(PlatformUnArchiver.decompressTar(tar, new BufferedInputStream(fis))) {
          decompressed =>
            val tarStream = limits.limit(decompressed)
            PlatformUnArchiver.readTarEntries(new CopyInputStream(tarStream, os))(limits.newEntry())
        }
        // the end-of-archive records and the rest of the last block were read and copied too
        os.flush()
      }

    def extract(
      archiveType: ArchiveType,
      archive: File,
      destDir: File,
      overwrite: Boolean
    ): Unit =
      archiveType match {
        case compressed: ArchiveType.Compressed =>
          // single file to decompress
          val proceed = defaultUnArchiver().extractCompressed(compressed, archive, destDir)
          Files.createDirectories(destDir.toPath)
          proceed()
        case tar: ArchiveType.Tar =>
          val maybeSudo = if (useSudo) Seq("sudo") else Nil
          val command   = maybeSudo ++ tarCommand ++ Seq("-xf", "-")
          Files.createDirectories(destDir.toPath)
          val limits = new ExtractionLimits(archive, maxSize, maxEntries)
          val proc = new ProcessBuilder()
            .command(command.asJava)
            .directory(destDir)
            .redirectInput(ProcessBuilder.Redirect.PIPE)
            .redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
          def closeStdin(): Unit =
            try proc.getOutputStream.close()
            catch {
              case _: IOException => // tar exited already
            }
          def error(cause: Throwable) =
            new RuntimeException(
              s"Error extracting $archive under $destDir (see tar command messages above)",
              cause
            )
          val stdin = new WriteFailureTrackingOutputStream(proc.getOutputStream)
          Try(pipeTar(tar, archive, limits, stdin)) match {
            case Success(()) =>
              closeStdin()
              val retCode = proc.waitFor()
              if (retCode != 0)
                throw error(null)
            case Failure(e: ExtractionLimitException) =>
              // stop tar right away, and wait for it to exit, so that it doesn't write anything
              // more, and the partial extraction can be removed
              proc.destroy()
              closeStdin()
              proc.waitFor()
              throw e
            case Failure(e) =>
              // tar exited early (broken pipe, or "Stream closed" if the JDK noticed it exited),
              // or the archive couldn't be read
              closeStdin()
              val retCode = proc.waitFor()
              if (retCode != 0)
                throw error(e)
              // if writing to it failed, tar stopped reading its input and exited successfully:
              // it extracted the whole archive as far as it's concerned (see above)
              if (!stdin.writeFailed)
                throw new ArchiverException(s"Error reading $archive", e)
          }
        case other =>
          defaultUnArchiver().extract(archiveType, archive, destDir, overwrite)
      }

    def inputStream(archiveType: ArchiveType.Compressed, is: InputStream): InputStream =
      defaultUnArchiver().inputStream(archiveType, is)
  }

  /** Records whether writing to `os` failed */
  private final class WriteFailureTrackingOutputStream(os: OutputStream)
      extends FilterOutputStream(os) {
    @volatile private var failed = false
    def writeFailed: Boolean     = failed
    private def track[T](f: => T): T =
      try f
      catch {
        case e: IOException =>
          failed = true
          throw e
      }
    override def write(b: Int): Unit                             = track(os.write(b))
    override def write(b: Array[Byte], off: Int, len: Int): Unit = track(os.write(b, off, len))
    override def flush(): Unit                                   = track(os.flush())
  }

  /** Copies to `os` everything read from `is`, including skipped bytes */
  private final class CopyInputStream(is: InputStream, os: OutputStream)
      extends FilterInputStream(is) {
    private lazy val skipBuffer   = Array.ofDim[Byte](16 * 1024)
    override def markSupported()  = false
    override def mark(limit: Int) = ()
    override def reset(): Unit    = throw new IOException("mark / reset not supported")
    override def read(): Int = {
      val b = super.read()
      if (b >= 0) os.write(b)
      b
    }
    override def read(b: Array[Byte], off: Int, len: Int): Int = {
      val read = super.read(b, off, len)
      if (read > 0) os.write(b, off, read)
      read
    }
    override def skip(n: Long): Long =
      if (n <= 0) 0L
      else {
        val read = this.read(skipBuffer, 0, Math.min(n, skipBuffer.length.toLong).toInt)
        if (read < 0) 0L else read.toLong
      }
  }

  /** Thrown when extracting an archive exceeds the limits of [[UnArchiver.default]] or
    * [[UnArchiver.priviledged]]
    */
  final class ExtractionLimitException(message: String) extends ArchiverException(message)

  private def maxSizeEntry    = ArchiveLimits.maxSizeEntry
  private def maxEntriesEntry = ArchiveLimits.maxEntriesEntry

  /** Default maximum size of the content extracted from an archive, in bytes (8 GiB)
    *
    * JDK or GraalVM archives are several hundreds of MB once extracted, so that leaves a lot of
    * room, while preventing archive bombs from filling the disk.
    */
  def defaultMaxSizeFallback: Long = ArchiveLimits.maxSizeFallback

  /** Default maximum number of entries extracted from an archive */
  def defaultMaxEntriesFallback: Long = ArchiveLimits.maxEntriesFallback

  /** Maximum size of the content extracted from an archive by [[default]], in bytes
    *
    * Can be set via the `COURSIER_ARCHIVE_MAX_SIZE` environment variable or the
    * `coursier.archive.max-size` Java property, as a number of bytes, optionally followed by K, M,
    * G, or T (like `32G`). 0 disables the limit.
    *
    * [[ArchiveCache]] also applies it when decompressing archives to check their integrity.
    */
  def defaultMaxSize: Long =
    ArchiveLimits.maxSize

  /** Maximum number of entries extracted from an archive by [[default]]
    *
    * Can be set via the `COURSIER_ARCHIVE_MAX_ENTRIES` environment variable or the
    * `coursier.archive.max-entries` Java property. 0 disables the limit.
    *
    * [[ArchiveCache]] also applies it when decompressing ZIP archives to check their integrity.
    */
  def defaultMaxEntries: Long =
    ArchiveLimits.maxEntries

  /** The umask of the current process
    *
    * Read once, when first needed, as reading it can require changing it temporarily (see
    * [[Umask.get]]). Best effort: falls back to the common `022` if it can't be read (JNA can't
    * load its native library, unsupported OS…), as a missing umask shouldn't prevent extracting
    * archives.
    *
    * In an object of its own rather than a lazy val, which would change the static initializer of
    * the UnArchiver object on Scala 3 (and MiMa reports that).
    */
  private object ProcessUmask {
    private def default: Int = Integer.parseInt("022", 8)
    val value: Int =
      if (Umask.available())
        try Umask.get()
        catch {
          case NonFatal(_) | _: LinkageError =>
            default
        }
      else
        default
  }

  /** Permission bits kept from archive entries: the `rwx` bits that the umask allows */
  private def permissionMask: Int = Integer.parseInt("777", 8) & ~ProcessUmask.value

  def default(): UnArchiver with OpenStream =
    new DefaultUnArchiver(defaultMaxSize, defaultMaxEntries)

  /** Wraps a stream of content extracted from `archive`, so that reading more than `maxSize` bytes
    * from it fails with [[ExtractionLimitException]]
    *
    * Meant for code reading content from archives itself, rather than via an [[UnArchiver]]. Pass
    * [[defaultMaxSize]] to apply the same limit as [[default]]. Zero or negative values disable the
    * limit.
    */
  def limitExtractedSize(archive: File, is: InputStream, maxSize: Long): InputStream =
    new ExtractionLimits(archive, maxSize, 0L).limit(is)

  /** An [[UnArchiver]] failing with [[ExtractionLimitException]] if an archive has more than
    * `maxEntries` entries, or more than `maxSize` bytes of content once extracted
    *
    * Zero or negative values disable the corresponding limit.
    */
  def default(maxSize: Long, maxEntries: Long): UnArchiver with OpenStream =
    new DefaultUnArchiver(maxSize, maxEntries)

  /** Default maximum size of the content extracted from an archive by [[priviledged]], in bytes (32
    * GiB)
    *
    * Higher than [[defaultMaxSizeFallback]], as [[priviledged]] is meant to extract Docker image
    * layers, that are whole file systems, and can legitimately be bigger than 8 GiB (CUDA or
    * machine learning images…). The `COURSIER_ARCHIVE_MAX_SIZE` environment variable and the
    * `coursier.archive.max-size` Java property override it too.
    */
  def priviledgedMaxSizeFallback: Long = 32L * 1024L * 1024L * 1024L

  private def priviledgedMaxSize: Long =
    ArchiveLimits.readLimit(maxSizeEntry, priviledgedMaxSizeFallback)

  /** An [[UnArchiver]] extracting tar archives with `sudo tar`, so that ownership and permissions
    * are kept
    *
    * Limits the size of the extracted content to [[priviledgedMaxSizeFallback]], and its number of
    * entries to [[defaultMaxEntries]], unless changed via the `COURSIER_ARCHIVE_MAX_SIZE` /
    * `COURSIER_ARCHIVE_MAX_ENTRIES` environment variables or the `coursier.archive.max-size` /
    * `coursier.archive.max-entries` Java properties.
    */
  def priviledged(): UnArchiver =
    new SudoAbleUnArchiver(true, priviledgedMaxSize, defaultMaxEntries)

  /** Like [[priviledged()]], with explicit limits (zero or negative values disable them) */
  def priviledged(maxSize: Long, maxEntries: Long): UnArchiver =
    new SudoAbleUnArchiver(true, maxSize, maxEntries)

  /** Like [[priviledged()]], but runs `tar` without sudo */
  def priviledgedTestMode(): UnArchiver =
    new SudoAbleUnArchiver(false, priviledgedMaxSize, defaultMaxEntries)

  /** Like [[priviledged(maxSize:Long,maxEntries:Long)*]], but runs `tar` without sudo */
  def priviledgedTestMode(maxSize: Long, maxEntries: Long): UnArchiver =
    new SudoAbleUnArchiver(false, maxSize, maxEntries)

  /** Like [[priviledgedTestMode(maxSize:Long,maxEntries:Long)*]], running `tarCommand` instead of
    * `tar` (with `-xf -` appended to it)
    */
  private[cache] def priviledgedTestMode(
    maxSize: Long,
    maxEntries: Long,
    tarCommand: Seq[String]
  ): UnArchiver =
    new SudoAbleUnArchiver(false, maxSize, maxEntries, tarCommand)
}
