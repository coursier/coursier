package coursier.cache.internal

import coursier.cache.ArchiveType
import org.apache.commons.compress.archivers.ar.{ArArchiveEntry, ArArchiveInputStream}
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.apache.commons.io.input.BoundedInputStream
import org.apache.tika.Tika
import org.codehaus.plexus.archiver.AbstractUnArchiver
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

import java.io.{BufferedInputStream, File, IOException, InputStream}
import java.nio.file.{Files, Paths}
import java.util.Date
import java.util.zip.GZIPInputStream

import scala.util.Using

/** Reads and extracts archives with plexus-archiver and commons-compress */
private[cache] object PlatformUnArchiver {

  type ArchiverException = org.codehaus.plexus.archiver.ArchiverException

  /** Guesses the MIME type of a stream from its first bytes */
  def detectMimeType(is: InputStream): String =
    (new Tika).detect(is)

  def decompress(archiveType: ArchiveType.Compressed, is: InputStream): InputStream =
    archiveType match {
      case ArchiveType.Gzip => new GZIPInputStream(is)
      case ArchiveType.Xz   => new XZCompressorInputStream(is)
    }

  def decompressTar(tar: ArchiveType.Tar, is: InputStream): InputStream =
    tar match {
      case ArchiveType.Tar  => is
      case ArchiveType.Tgz  => new GZIPInputStream(is)
      case ArchiveType.Tbz2 => new BZip2CompressorInputStream(is, true)
      case ArchiveType.Txz  => new XZCompressorInputStream(is)
      case ArchiveType.Tzst => new ZstdCompressorInputStream(is)
    }

  /** Reads a tar stream up to its end, calling `onEntry` for each of its entries */
  def readTarEntries(is: InputStream)(onEntry: => Unit): Unit = {
    val tis = new TarArchiveInputStream(is)
    while (tis.getNextEntry != null)
      onEntry
  }

  def extract(
    archiveType: ArchiveType,
    archive: File,
    destDir: File,
    limits0: ExtractionLimits,
    linkChecker0: SymbolicLinkChecker,
    permissionMask0: Int
  ): Unit = {
    val unArchiver: org.codehaus.plexus.archiver.UnArchiver =
      archiveType match {
        case c: ArchiveType.Compressed =>
          sys.error(s"Should not happen: $c is not a multi-file archive type")
        case ArchiveType.Zip =>
          new ZipUnArchiver with CheckSymbolicLinks with LimitExtraction
            with LimitZipSymbolicLinks with MaskPermissions {
            def checker        = linkChecker0
            def limits         = limits0
            def permissionMask = permissionMask0
          }
        case ArchiveType.Ar =>
          new org.codehaus.plexus.archiver.AbstractUnArchiver with LimitExtraction
            with MaskPermissions {
            def limits         = limits0
            def permissionMask = permissionMask0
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
                  val ais                   = new ArArchiveInputStream(new BufferedInputStream(fis))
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
        case ArchiveType.Tar =>
          new TarUnArchiver with CheckSymbolicLinks with LimitExtraction with MaskPermissions {
            def checker        = linkChecker0
            def limits         = limits0
            def permissionMask = permissionMask0
          }
        case ArchiveType.Tgz =>
          new TarGZipUnArchiver with CheckSymbolicLinks with LimitExtraction
            with MaskPermissions {
            def checker        = linkChecker0
            def limits         = limits0
            def permissionMask = permissionMask0
          }
        case ArchiveType.Tbz2 =>
          new TarBZip2UnArchiver with CheckSymbolicLinks with LimitExtraction
            with MaskPermissions {
            def checker        = linkChecker0
            def limits         = limits0
            def permissionMask = permissionMask0
          }
        case ArchiveType.Txz =>
          new TarXZUnArchiver with CheckSymbolicLinks with LimitExtraction
            with MaskPermissions {
            def checker        = linkChecker0
            def limits         = limits0
            def permissionMask = permissionMask0
          }
        case ArchiveType.Tzst =>
          new TarZstdUnArchiver with CheckSymbolicLinks with LimitExtraction
            with MaskPermissions {
            def checker        = linkChecker0
            def limits         = limits0
            def permissionMask = permissionMask0
          }
      }

    unArchiver.setOverwrite(false)
    unArchiver.setSourceFile(archive)
    unArchiver.setDestDirectory(destDir)
    unArchiver.extract()
  }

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
    def permissionMask: Int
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
        Option(mode).map(m => (m & permissionMask): Integer).orNull,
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
}
