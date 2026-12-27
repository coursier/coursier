package coursier.launcher

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, FileNotFoundException}
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.jar.{Attributes, JarFile, Manifest}
import java.util.zip.{CRC32, ZipEntry, ZipException, ZipOutputStream}

import coursier.launcher.internal.{FileUtil, PlatformLauncher, WrappedZipInputStream}

object BootstrapGenerator extends Generator[Parameters.Bootstrap] {

  def generate(parameters: Parameters.Bootstrap, output: Path): Unit = {

    val bootstrapResourcePath0 = parameters.bootstrapResourcePathOpt.getOrElse {
      bootstrapResourcePath(parameters.hasResources, parameters.proguarded)
    }

    FileUtil.withOutputStream(output) { os =>

      for (p <- parameters.finalPreambleOpt.map(_.value))
        os.write(p)

      val zos = PlatformLauncher.zipOutputStream(os)

      val content0 =
        if (parameters.hybridAssembly)
          parameters.content.headOption match {
            case None =>
              // shouldn't happen
              parameters.content
            case Some(c) =>
              val resources = c.entries.collect { case r: ClassPathEntry.Resource => r }

              if (resources.isEmpty)
                parameters.content
              else {
                val files =
                  resources.map(r =>
                    () => WrappedZipInputStream.create(new ByteArrayInputStream(r.content))
                  )

                AssemblyGenerator.writeEntries(files.map(Left(_)), zos, parameters.rules)

                val remaining = c.entries.collect { case u: ClassPathEntry.Url => u }
                if (remaining.isEmpty)
                  parameters.content.drop(1)
                else {
                  val c0 = c.copy(entries = remaining)
                  c0 +: parameters.content.drop(1)
                }
              }
          }
        else
          parameters.content

      writeZip(
        zos,
        content0,
        parameters.mainClass,
        bootstrapResourcePath0,
        parameters.deterministic,
        parameters.extraZipEntries,
        parameters.javaProperties,
        parameters.pythonJep,
        parameters.python,
        parameters.extraContent,
        parameters.manifestAttributes
      )

      zos.close()
    }

    FileUtil.tryMakeExecutable(output)
  }

  private def writeZip(
    outputZip: ZipOutputStream,
    content: Seq[ClassLoaderContent],
    mainClass: String,
    bootstrapResourcePath: String,
    deterministic: Boolean,
    extraZipEntries: Seq[(ZipEntry, Array[Byte])],
    properties: Seq[(String, String)],
    pythonJep: Boolean,
    python: Boolean,
    extraContent: Map[String, Seq[ClassLoaderContent]],
    manifestAttributes: Seq[(String, String)]
  ): Unit = {

    val content0 = ClassLoaderContent.withUniqueFileNames(content)
    val extraContent0 = extraContent.toVector.map {
      case (name, content) =>
        (name, ClassLoaderContent.withUniqueFileNames(content))
    }

    val bootstrapJar =
      FileUtil.readFully {
        val is =
          Thread.currentThread().getContextClassLoader.getResourceAsStream(bootstrapResourcePath)
        if (is == null) {
          val is0 = PlatformLauncher.resource(BootstrapGenerator.getClass, bootstrapResourcePath)
          if (is0 == null)
            throw new FileNotFoundException(s"Resource $bootstrapResourcePath")
          else
            is0
        }
        else
          is
      }

    val bootstrapEntries = {
      val bootstrapZip = WrappedZipInputStream.create(new ByteArrayInputStream(bootstrapJar))
      try bootstrapZip.entriesWithData().toVector
      finally bootstrapZip.close()
    }

    // The manifest, whether it comes from extraZipEntries or from the bootstrap launcher, gets
    // manifestAttributes
    var wroteManifest = false
    def isManifest(ent: ZipEntry): Boolean =
      ent.getName == JarFile.MANIFEST_NAME
    def manifestEntry(ent: ZipEntry, content: Array[Byte]): (ZipEntry, Array[Byte]) =
      if (manifestAttributes.isEmpty || !isManifest(ent)) (ent, content)
      else {
        val ent0 = new ZipEntry(ent.getName)
        ent0.setTime(ent.getTime)
        (ent0, withAttributes(content, manifestAttributes))
      }

    for ((ent0, content0) <- extraZipEntries) {
      val (ent, content) = manifestEntry(ent0, content0)
      try outputZip.putNextEntry(ent)
      catch {
        case _: ZipException if ent.isDirectory =>
        // likely a duplicate entry error, ignoring it for directories
      }
      outputZip.write(content)
      outputZip.closeEntry()
      if (isManifest(ent))
        wroteManifest = true
    }

    for ((ent0, data0) <- bootstrapEntries) {
      val (ent, data) = manifestEntry(ent0, data0)
      val writeData =
        try {
          outputZip.putNextEntry(ent)
          if (isManifest(ent))
            wroteManifest = true
          true
        }
        catch {
          case _: ZipException if ent.isDirectory =>
            // likely a duplicate entry error, ignoring it for directories
            false
          case e: ZipException if PlatformLauncher.isDuplicateEntry(e) =>
            // bootstrap entry already in user entries, assuming the user entry will work fine
            false
        }
      if (writeData)
        outputZip.write(data)
      outputZip.closeEntry()
    }

    val time =
      if (deterministic)
        0
      else
        System.currentTimeMillis()

    def putStringEntry(name: String, content: String): Unit = {
      val entry = new ZipEntry(name)
      entry.setTime(time)

      outputZip.putNextEntry(entry)
      outputZip.write(content.getBytes(StandardCharsets.UTF_8))
      outputZip.closeEntry()
    }

    def putBinaryEntry(
      name: String,
      lastModified: Long,
      b: Array[Byte],
      compressed: Boolean = true
    ): Unit = {
      val entry = new ZipEntry(name)
      entry.setTime(lastModified)
      entry.setSize(b.length)
      if (!compressed) {
        // entry.setCompressedSize(b.length)
        val crc32 = new CRC32
        crc32.update(b)
        entry.setCrc(crc32.getValue)
        entry.setMethod(ZipEntry.STORED)
      }

      outputZip.putNextEntry(entry)
      outputZip.write(b)
      outputZip.closeEntry()
    }

    val allContent = Seq("bootstrap" -> content0) ++ extraContent0
    for ((name, content0) <- allContent) {
      val len = content0.length
      for ((c, idx) <- content0.zipWithIndex) {

        val urlEntries = c.entries.collect {
          case u: ClassPathEntry.Url =>
            u
        }
        val urls = urlEntries.map(_.url)
        val resources = c.entries.collect {
          case r: ClassPathEntry.Resource =>
            r.fileName
        }

        val suffix = if (idx == len - 1) "" else "-" + (idx + 1)

        // really needed to sort here?
        putStringEntry(resourceDir + s"$name-jar-urls" + suffix, urls.mkString("\n"))
        // One line per URL above, empty when no digest is known for it.
        // Older launchers ignore this entry, and newer ones accept launchers without it.
        if (urlEntries.exists(_.sha256.nonEmpty))
          putStringEntry(
            resourceDir + s"$name-jar-sha256" + suffix,
            urlEntries.map(_.sha256.getOrElse("")).mkString("\n")
          )
        putStringEntry(
          resourceDir + s"$name-jar-resources" + suffix,
          resources.mkString("\n")
        )

        if (c.loaderName.nonEmpty)
          putStringEntry(resourceDir + s"$name-loader-name" + suffix, c.loaderName)
      }

      val nameDir =
        if (name == "bootstrap") ""
        else name + "/"
      for (e <- content0.flatMap(_.entries).collect { case e: ClassPathEntry.Resource => e })
        putBinaryEntry(
          // FIXME Use name here too
          s"${resourceDir}jars/$nameDir${e.fileName}",
          e.lastModified,
          e.content,
          compressed = false
        )
    }

    if (!wroteManifest && manifestAttributes.nonEmpty)
      throw new IllegalArgumentException(
        s"No ${JarFile.MANIFEST_NAME} in bootstrap launcher $bootstrapResourcePath, " +
          "cannot add manifest attributes to it"
      )

    val propFileContent =
      (("bootstrap.mainClass" -> mainClass) +: properties)
        .map {
          case (k, v) =>
            assert(!v.contains("\n"), s"Invalid ${"\\n"} character in property $k")
            s"$k=$v"
        }
        .mkString("\n")
    putStringEntry(resourceDir + "bootstrap.properties", propFileContent)

    if (pythonJep)
      putBinaryEntry(resourceDir + "set-python-jep-properties", time, Array.emptyByteArray)
    if (python)
      putBinaryEntry(resourceDir + "set-python-properties", time, Array.emptyByteArray)

    outputZip.closeEntry()
  }

  def resourceDir: String = "coursier/bootstrap/launcher/"

  /** `manifest` (the content of a manifest file), with `attributes` added to its main section,
    * overriding those of the same name - except `Main-Class`, that starts the bootstrap launcher
    */
  private def withAttributes(
    manifest: Array[Byte],
    attributes: Seq[(String, String)]
  ): Array[Byte] = {
    val manifest0 = new Manifest(new ByteArrayInputStream(manifest))
    val main      = manifest0.getMainAttributes
    for ((name, value) <- attributes) {
      val name0 = new Attributes.Name(name)
      if (name0 == Attributes.Name.MAIN_CLASS)
        throw new IllegalArgumentException(
          s"Cannot set ${Attributes.Name.MAIN_CLASS} in the manifest of a bootstrap launcher"
        )
      main.put(name0, value)
    }
    val baos = new ByteArrayOutputStream
    manifest0.write(baos)
    baos.toByteArray
  }

  private def bootstrapResourcePath(hasResources: Boolean, proguarded: Boolean) =
    (hasResources, proguarded) match {
      case (true, true) =>
        "bootstrap-resources.jar"
      case (true, false) =>
        "bootstrap-resources-orig.jar"
      case (false, true) =>
        "bootstrap.jar"
      case (false, false) =>
        "bootstrap-orig.jar"
    }

}
