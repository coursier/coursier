package coursier.cache

import coursier.exec.Umask
import org.apache.commons.compress.archivers.ar.{ArArchiveEntry, ArArchiveInputStream}
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.apache.commons.io.input.{BoundedInputStream, CountingInputStream}
import org.codehaus.plexus.archiver.{AbstractUnArchiver, ArchiverException}
import org.codehaus.plexus.archiver.tar.{
  TarBZip2UnArchiver,
  TarGZipUnArchiver,
  TarXZUnArchiver,
  TarZstdUnArchiver,
  TarUnArchiver
}
import org.codehaus.plexus.archiver.zip.ZipUnArchiver
import org.codehaus.plexus.components.io.filemappers.FileMapper
import org.codehaus.plexus.components.io.resources.PlexusIoResource

import java.io.{
  BufferedInputStream,
  File,
  FilterInputStream,
  FilterOutputStream,
  IOException,
  InputStream,
  OutputStream
}
import java.nio.file.{Files, Path, Paths}
import java.util.Date
import java.util.zip.GZIPInputStream

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.{Failure, Success, Try, Using}
import scala.util.control.NonFatal

import coursier.cache.internal.ArchiveLimits
import coursier.util.EnvEntry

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
    ): () => Unit =
      archiveType match {
        case ArchiveType.Gzip =>
          () => {
            // TODO Case-insensitive stripSuffix?
            val dest = new File(destDir, archive.getName.stripSuffix(".gz"))

            var fis: InputStream      = null
            var fos: OutputStream     = null
            var gzis: GZIPInputStream = null
            try {
              val limits = new ExtractionLimits(archive, maxSize, maxEntries)
              limits.newEntry()
              fis = Files.newInputStream(archive.toPath)
              gzis = new GZIPInputStream(fis, 64 * 1024)
              val is = limits.limit(gzis)
              fos = Files.newOutputStream(dest.toPath)

              val buf  = Array.ofDim[Byte](16 * 1024)
              var read = -1
              while ({
                read = is.read(buf)
                read >= 0
              })
                if (read > 0)
                  fos.write(buf, 0, read)
              fos.flush()
            }
            finally {
              if (gzis != null) gzis.close()
              if (fos != null) fos.close()
              if (fis != null) fis.close()
            }
          }
        case ArchiveType.Xz =>
          () => {
            // TODO Case-insensitive stripSuffix?
            val dest = new File(destDir, archive.getName.stripSuffix(".xz"))

            var fis: InputStream             = null
            var fos: OutputStream            = null
            var xis: XZCompressorInputStream = null
            try {
              val limits = new ExtractionLimits(archive, maxSize, maxEntries)
              limits.newEntry()
              fis = Files.newInputStream(archive.toPath)
              xis = new XZCompressorInputStream(new BufferedInputStream(fis, 64 * 1024))
              val is = limits.limit(xis)
              fos = Files.newOutputStream(dest.toPath)

              val buf  = Array.ofDim[Byte](16 * 1024)
              var read = -1
              while ({
                read = is.read(buf)
                read >= 0
              })
                if (read > 0)
                  fos.write(buf, 0, read)
              fos.flush()
            }
            finally {
              if (xis != null) xis.close()
              if (fos != null) fos.close()
              if (fis != null) fis.close()
            }
          }
      }

    def extract(
      archiveType: ArchiveType,
      archive: File,
      destDir: File,
      overwrite: Boolean
    ): Unit = {
      lazy val linkChecker = new SymbolicLinkChecker(destDir.toPath)
      lazy val limits0     = new ExtractionLimits(archive, maxSize, maxEntries)
      val unArchiver: Either[() => Unit, org.codehaus.plexus.archiver.UnArchiver] =
        archiveType match {
          case c: ArchiveType.Compressed =>
            Left(extractCompressed(c, archive, destDir))
          case ArchiveType.Zip =>
            Right {
              new ZipUnArchiver with CheckSymbolicLinks with LimitExtraction
                with LimitZipSymbolicLinks with MaskPermissions {
                def checker = linkChecker
                def limits  = limits0
              }
            }
          case ArchiveType.Ar =>
            val unArc: org.codehaus.plexus.archiver.UnArchiver =
              new org.codehaus.plexus.archiver.AbstractUnArchiver with LimitExtraction
                with MaskPermissions {
                def limits = limits0
                def fileInfo(entry: ArArchiveEntry): PlexusIoResource =
                  new PlexusIoResource {
                    def getName         = entry.getName
                    def isSymbolicLink  = false
                    def getContents     = ???
                    def getLastModified = entry.getLastModified
                    def getSize         = entry.getSize
                    def getURL          = null
                    def isDirectory     = entry.isDirectory
                    def isExisting      = true
                    def isFile          = !isDirectory
                  }
                def execute(): Unit = execute("", getDestDirectory)
                // based on org.codehaus.plexus.archiver.zip.AbstractZipUnArchiver
                def execute(path: String, outputDirectory: File): Unit =
                  try
                    Using.resource(Files.newInputStream(getSourceFile.toPath)) { fis =>
                      val ais = new ArArchiveInputStream(new BufferedInputStream(fis))
                      var entry: ArArchiveEntry = null
                      // not needed ??? supposed to allow to protect against zip bombs
                      var remainingSpace: Long = Long.MaxValue
                      while ({
                        entry = ais.getNextEntry
                        entry != null
                      })
                        if (
                          entry.getName.startsWith(path) &&
                          isSelected(entry.getName, fileInfo(entry))
                        ) {
                          val bis = BoundedInputStream.builder()
                            .setInputStream(ais)
                            .setMaxCount(remainingSpace + 1)
                            .get()
                          extractFile(
                            getSourceFile,
                            outputDirectory,
                            bis,
                            entry.getName,
                            entry.getLastModifiedDate,
                            entry.isDirectory,
                            Some(entry.getMode).filter(_ != 0).map(x => x: Integer).orNull,
                            null,
                            getFileMappers
                          )
                          remainingSpace -= bis.getCount
                          if (remainingSpace < 0)
                            throw new ArchiverException("Maximum output size limit reached")
                        }
                    }
                  catch {
                    case ex: IOException =>
                      throw new ArchiverException(
                        "Error while expanding " + getSourceFile.getAbsolutePath,
                        ex
                      )
                  }
              }
            Right(unArc)
          case ArchiveType.Tar =>
            Right {
              new TarUnArchiver with CheckSymbolicLinks with LimitExtraction with MaskPermissions {
                def checker = linkChecker
                def limits  = limits0
              }
            }
          case ArchiveType.Tgz =>
            Right {
              new TarGZipUnArchiver with CheckSymbolicLinks with LimitExtraction
                with MaskPermissions {
                def checker = linkChecker
                def limits  = limits0
              }
            }
          case ArchiveType.Tbz2 =>
            Right {
              new TarBZip2UnArchiver with CheckSymbolicLinks with LimitExtraction
                with MaskPermissions {
                def checker = linkChecker
                def limits  = limits0
              }
            }
          case ArchiveType.Txz =>
            Right {
              new TarXZUnArchiver with CheckSymbolicLinks with LimitExtraction
                with MaskPermissions {
                def checker = linkChecker
                def limits  = limits0
              }
            }
          case ArchiveType.Tzst =>
            Right {
              new TarZstdUnArchiver with CheckSymbolicLinks with LimitExtraction
                with MaskPermissions {
                def checker = linkChecker
                def limits  = limits0
              }
            }
        }

      Files.createDirectories(destDir.toPath)

      unArchiver match {
        case Left(f) =>
          f()
        case Right(u) =>
          u.setOverwrite(false)
          u.setSourceFile(archive)
          u.setDestDirectory(destDir)
          u.extract()
          linkChecker.checkAll()
      }
    }

    def inputStream(archiveType: ArchiveType.Compressed, is: InputStream): InputStream =
      archiveType match {
        case ArchiveType.Gzip => new GZIPInputStream(is)
        case ArchiveType.Xz   => new XZCompressorInputStream(is)
      }
  }

  /** Extracts archives with plexus-archiver and commons-compress, apart from tar archives, that are
    * extracted by running the `tar` command (with sudo if `useSudo` is true), so that ownership and
    * permissions are kept
    *
    * Tar archives are decompressed and read in the JVM, and piped to `tar -xf -`, so that the
    * extraction limits apply to them too. For them, the size limit applies to the uncompressed tar
    * stream given to `tar` (headers and padding included), that bounds what `tar` can write
    * whatever the way it parses entries, and the entry limit to the entries commons-compress reads.
    *
    * `tar` may exit successfully before having read all of its input: bsdtar (the `tar` of macOS)
    * stops reading at the end-of-archive marker, leaving unread the padding up to the end of the
    * last tar record, that commons-compress reads and copies. Failing to write to `tar` is fine
    * then, its exit code tells whether the extraction succeeded.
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

    private def decompress(tar: ArchiveType.Tar, is: InputStream): InputStream =
      tar match {
        case ArchiveType.Tar  => is
        case ArchiveType.Tgz  => new GZIPInputStream(is)
        case ArchiveType.Tbz2 => new BZip2CompressorInputStream(is, true)
        case ArchiveType.Txz  => new XZCompressorInputStream(is)
        case ArchiveType.Tzst => new ZstdCompressorInputStream(is)
      }

    // Reads the tar stream of archive, and writes it to os as it goes
    private def pipeTar(
      tar: ArchiveType.Tar,
      archive: File,
      limits: ExtractionLimits,
      os: OutputStream
    ): Unit =
      Using.resource(Files.newInputStream(archive.toPath)) { fis =>
        val tarStream = limits.limit(decompress(tar, new BufferedInputStream(fis)))
        val tis       = new TarArchiveInputStream(new CopyInputStream(tarStream, os))
        while (tis.getNextEntry != null)
          limits.newEntry()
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

  /** Limits on the total size and number of entries written when extracting an archive
    *
    * Guards against archive bombs, small archives that expand to huge sizes or numbers of files.
    * Limits that are zero or negative are ignored.
    */
  private final class ExtractionLimits(archive: File, maxSize: Long, maxEntries: Long) {
    private var size    = 0L
    private var entries = 0L

    private def fail(what: String, limit: Long, entry: EnvEntry): Nothing =
      throw new ExtractionLimitException(
        ArchiveLimits.exceededMessage(s"Extracting $archive", what, limit, entry)
      )

    /** To be called before each entry is extracted */
    def newEntry(): Unit = {
      entries += 1
      if (maxEntries > 0 && entries > maxEntries)
        fail("number of entries", maxEntries, maxEntriesEntry)
    }

    /** Wraps a stream of extracted content, so that it fails if the size limit is exceeded */
    def limit(is: InputStream): InputStream =
      new FilterInputStream(is) {
        private def count(read: Long): Unit =
          if (read > 0) {
            size += read
            if (maxSize > 0 && size > maxSize)
              fail("extracted size", maxSize, maxSizeEntry)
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

  /** Thrown when extracting an archive exceeds the limits of [[UnArchiver.default]] or
    * [[UnArchiver.priviledged]]
    */
  final class ExtractionLimitException(message: String) extends ArchiverException(message)

  /** Mixed into plexus unarchivers, to enforce extraction limits */
  private trait LimitExtraction extends AbstractUnArchiver {
    def limits: ExtractionLimits
    override protected def extractFile(
      srcF: File,
      dir: File,
      compressedInputStream: InputStream,
      entryName: String,
      entryDate: Date,
      isDirectory: Boolean,
      mode: Integer,
      symlinkDestination: String,
      fileMappers: Array[FileMapper]
    ): Unit = {
      limits.newEntry()
      super.extractFile(
        srcF,
        dir,
        if (compressedInputStream == null) null else limits.limit(compressedInputStream),
        entryName,
        entryDate,
        isDirectory,
        mode,
        symlinkDestination,
        fileMappers
      )
    }
  }

  /** Mixed into plexus unarchivers, to mask the permissions of the files they extract
    *
    * plexus-archiver applies the permissions of archive entries as is, ignoring the umask, so that
    * archives can create group or world-writable files (like a JVM's `bin/java`), that other local
    * users could modify. This applies the umask of the current process to them, like `tar` does for
    * non-root users. setuid / setgid / sticky bits are dropped too (plexus-archiver can't set them
    * anyway).
    */
  private trait MaskPermissions extends AbstractUnArchiver {
    override protected def extractFile(
      srcF: File,
      dir: File,
      compressedInputStream: InputStream,
      entryName: String,
      entryDate: Date,
      isDirectory: Boolean,
      mode: Integer,
      symlinkDestination: String,
      fileMappers: Array[FileMapper]
    ): Unit =
      super.extractFile(
        srcF,
        dir,
        compressedInputStream,
        entryName,
        entryDate,
        isDirectory,
        Option(mode).map(m => (m & UnArchiver.permissionMask): Integer).orNull,
        symlinkDestination,
        fileMappers
      )
  }

  /** Mixed into plexus unarchivers, to check the symbolic links they extract
    *
    * plexus-archiver checks that archive entries aren't written outside of the extraction
    * directory, but it creates symbolic links pointing anywhere, like `foo -> /home/user`.
    */
  private trait CheckSymbolicLinks extends AbstractUnArchiver {
    def checker: SymbolicLinkChecker
    override protected def extractFile(
      srcF: File,
      dir: File,
      compressedInputStream: InputStream,
      entryName: String,
      entryDate: Date,
      isDirectory: Boolean,
      mode: Integer,
      symlinkDestination: String,
      fileMappers: Array[FileMapper]
    ): Unit = {
      if (symlinkDestination != null && symlinkDestination.nonEmpty) {
        val mappedEntryName = Option(fileMappers).getOrElse(Array.empty[FileMapper])
          .foldLeft(entryName)((name, mapper) => mapper.getMappedFileName(name))
        checker.checkEntry(mappedEntryName, Paths.get(symlinkDestination))
      }
      super.extractFile(
        srcF,
        dir,
        compressedInputStream,
        entryName,
        entryDate,
        isDirectory,
        mode,
        symlinkDestination,
        fileMappers
      )
    }
  }

  /** Maximum length of the target of symbolic links in zip archives, in bytes
    *
    * Linux' PATH_MAX, the maximum length of symbolic link targets there (it's even lower on macOS)
    */
  private def maxZipSymbolicLinkTargetLength = 4096

  /** Mixed into plexus zip unarchivers, to bound the size of symbolic link targets
    *
    * The target of a symbolic link is the content of its zip entry, that plexus-archiver reads
    * fully in memory (via commons-compress `ZipFile#getUnixSymlink`) before calling `extractFile`,
    * so neither [[LimitExtraction]] nor the plexus `maxOutputSize` limit apply to it. A small
    * compressed link entry could make it read GBs in memory. `isSelected` is called right before
    * that, so we check the size of link entries there, reading at most a few KB of them.
    */
  private trait LimitZipSymbolicLinks extends AbstractUnArchiver {
    override protected def isSelected(fileName: String, fileInfo: PlexusIoResource): Boolean = {
      if (fileInfo.isSymbolicLink) {
        def fail(): Nothing =
          throw new ArchiverException(
            s"Symbolic link $fileName in $getSourceFile has a target longer than " +
              s"$maxZipSymbolicLinkTargetLength bytes"
          )
        // the size in the archive can't be trusted, the actual content is checked below
        if (fileInfo.getSize > maxZipSymbolicLinkTargetLength)
          fail()
        val tooLong =
          try
            Using.resource(fileInfo.getContents) { is =>
              // reads at most maxZipSymbolicLinkTargetLength + 1 bytes
              val buf   = new Array[Byte](maxZipSymbolicLinkTargetLength + 1)
              var total = 0
              var read  = 0
              while (
                total < buf.length && {
                  read = is.read(buf, total, buf.length - total)
                  read >= 0
                }
              )
                total += read
              total > maxZipSymbolicLinkTargetLength
            }
          catch {
            case e: IOException =>
              throw new ArchiverException(
                s"Error reading symbolic link $fileName in $getSourceFile",
                e
              )
          }
        if (tooLong)
          fail()
      }
      super.isSelected(fileName, fileInfo)
    }
  }

  /** Checks that symbolic links extracted under `root` don't point outside of it
    *
    * Each link is checked before it's created, against what has been extracted so far. But a link
    * accepted at that point can end up outside of `root` because of a link extracted later, like
    * `sub/b -> c/../foo` followed by `sub/c -> ..`, so `checkAll` checks them all again once the
    * extraction is done, without having to walk the extracted files.
    *
    * Link targets are resolved by asking the file system whether each of their components is a
    * symbolic link, rather than by keeping track of the extracted entries, so that names are
    * matched the way the file system matches them (case-insensitive ones, Windows short names…)
    */
  private final class SymbolicLinkChecker(root0: Path) {

    private val root = root0.toAbsolutePath.normalize

    // Maximum number of symbolic links followed when resolving a target, like Linux' MAXSYMLINKS
    private def maxLinks = 40

    // Links extracted so far, as entry paths relative to root
    private val links = new mutable.LinkedHashSet[Path]

    private def fail(entry: Path, target: Path, reason: String): Nothing =
      throw new ArchiverException(s"Symbolic link $entry -> $target $reason, in $root")

    // Resolves `target` relative to `dir`, both under `root`, and returns the number of symbolic
    // links followed so far, or None if it ends up outside of `root`
    private def resolve(
      entry: Path,
      dir: Path,
      target: Path,
      linkCount: Int
    ): Option[(Path, Int)] =
      if (target.isAbsolute || target.getRoot != null)
        fail(entry, target, "has an absolute target")
      else
        target.iterator().asScala.map(_.toString).foldLeft(Option((dir, linkCount))) {
          case (None, _) => None
          case (Some((current, _)), "..") if current == root =>
            None
          case (Some((current, count)), "..") =>
            Some((current.getParent, count))
          case (acc @ Some(_), "" | ".") =>
            acc
          case (Some((current, count)), name) =>
            val next = current.resolve(name)
            if (Files.isSymbolicLink(next))
              if (count >= maxLinks)
                fail(entry, target, "goes through too many symbolic links")
              else
                resolve(entry, current, Files.readSymbolicLink(next), count + 1)
            else
              Some((next, count))
        }

    // `entry` is relative to root
    private def checkLink(entry: Path, target: Path): Unit = {
      // where the directory of entry actually is, following symbolic links
      val dirOpt = resolve(entry, root, Option(entry.getParent).getOrElse(Paths.get("")), 0)
      val isInside = dirOpt.exists {
        case (dir, _) =>
          resolve(entry, dir, target, 0).nonEmpty
      }
      if (!isInside)
        fail(entry, target, "points outside of the extraction directory")
    }

    // Where a link is to be created, following the symbolic links extracted so far
    private def locate(entryName: String): Path = {
      def outside(): Nothing =
        throw new ArchiverException(s"Entry is outside of the target directory ($entryName)")
      val entry = Paths.get(entryName)
      if (entry.isAbsolute || entry.getRoot != null)
        outside()
      val parent = Option(entry.getParent).getOrElse(Paths.get(""))
      resolve(entry, root, parent, 0) match {
        case Some((dir, _)) =>
          entry.getFileName.toString match {
            case "" | "."            => dir
            case ".." if dir == root => outside()
            case ".."                => dir.getParent
            case name                => dir.resolve(name)
          }
        case None =>
          outside()
      }
    }

    /** Checks a link entry, before it's extracted
      *
      * The link is checked from where it's actually created: `a/b/../c` isn't the same as `a/c` if
      * `a/b` is a symbolic link.
      */
    def checkEntry(entryName: String, target: Path): Unit = {
      val entry = root.relativize(locate(entryName))
      checkLink(entry, target)
      links += entry
    }

    /** Checks again all the links extracted so far */
    def checkAll(): Unit =
      for (entry <- links) {
        val link = root.resolve(entry)
        // plexus-archiver doesn't create links if something already exists at their path
        if (Files.isSymbolicLink(link))
          checkLink(entry, Files.readSymbolicLink(link))
      }
  }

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
