package coursier.launcher

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.jar.{Attributes, JarFile, Manifest}
import java.util.zip.{CRC32, ZipEntry, ZipOutputStream}

import coursier.launcher.internal.FileUtil
import coursier.launcher.internal.zip.ZipFile
import utest._

import scala.jdk.CollectionConverters._

object GeneratorTests extends TestSuite {

  private def withTempDir[T](f: Path => T): T = {
    val dir = Files.createTempDirectory("launcher-generator-tests")
    try f(dir)
    finally {
      for (file <- Option(dir.toFile.listFiles()).toSeq.flatten)
        file.delete()
      Files.deleteIfExists(dir)
    }
  }

  private def writeJar(path: Path, entries: (String, String)*): Path = {
    val zos = new ZipOutputStream(Files.newOutputStream(path))
    for ((name, content) <- entries) {
      val bytes = content.getBytes(StandardCharsets.UTF_8)
      val ent   = new ZipEntry(name)
      if (name.startsWith("stored")) {
        val crc = new CRC32
        crc.update(bytes)
        ent.setMethod(ZipEntry.STORED)
        ent.setSize(bytes.length)
        ent.setCrc(crc.getValue)
      }
      zos.putNextEntry(ent)
      zos.write(bytes)
      zos.closeEntry()
    }
    zos.close()
    path
  }

  private def readZip(path: Path): Map[String, Array[Byte]] = {
    val zf = new ZipFile(path.toFile)
    try {
      val entries = zf.entries().asScala.toVector
      val names   = entries.map(_.getName)
      assert(names == names.distinct)
      entries.map(e => e.getName -> FileUtil.readFully(zf.getInputStream(e))).toMap
    }
    finally zf.close()
  }

  private def text(entries: Map[String, Array[Byte]], name: String): String =
    new String(entries(name), StandardCharsets.UTF_8)

  private def manifest(entries: Map[String, Array[Byte]]): Attributes =
    new Manifest(new ByteArrayInputStream(entries(JarFile.MANIFEST_NAME))).getMainAttributes

  private val resourceDir = BootstrapGenerator.resourceDir

  val tests = Tests {

    test("bootstrap") {
      val url = "https://example.com/a.jar"
      val params = Parameters.Bootstrap(
        Seq(ClassLoaderContent(Seq(ClassPathEntry.Url(url)))),
        "a.Main"
      )
      test("urls") {
        for (proguarded <- Seq(true, false))
          withTempDir { dir =>
            val dest = dir.resolve("launcher")
            BootstrapGenerator.generate(
              params.copy(
                proguarded = proguarded,
                javaProperties = Seq("foo" -> "bar"),
                manifestAttributes = Seq("Some-Attribute" -> "value")
              ),
              dest
            )
            assert(new String(Files.readAllBytes(dest).take(2), StandardCharsets.UTF_8) == "#!")

            val entries = readZip(dest)
            assert(text(entries, resourceDir + "bootstrap-jar-urls") == url)
            assert(text(entries, resourceDir + "bootstrap-jar-resources").isEmpty)
            val props = text(entries, resourceDir + "bootstrap.properties").linesIterator.toSeq
            assert(props == Seq("bootstrap.mainClass=a.Main", "foo=bar"))

            val attr = manifest(entries)
            assert(attr.getValue("Some-Attribute") == "value")
            val mainClass = Option(attr.getValue("Main-Class")).getOrElse("")
            assert(entries.contains(mainClass.replace('.', '/') + ".class"))
          }
      }
      test("resources") {
        withTempDir { dir =>
          val jar      = Files.readAllBytes(writeJar(dir.resolve("a.jar"), "a/a.txt" -> "a"))
          val resource = ClassPathEntry.Resource("a.jar", 1000000000000L, jar)
          val params0 = params.copy(
            content = Seq(ClassLoaderContent(Seq(resource, ClassPathEntry.Url(url))))
          )
          val standalone = dir.resolve("standalone")
          BootstrapGenerator.generate(params0, standalone)
          val entries = readZip(standalone)
          assert(text(entries, resourceDir + "bootstrap-jar-resources") == "a.jar")
          assert(entries(resourceDir + "jars/a.jar").sameElements(jar))
          val hybrid = dir.resolve("hybrid")
          BootstrapGenerator.generate(params0.copy(hybridAssembly = true), hybrid)
          val entries0 = readZip(hybrid)
          assert(text(entries0, "a/a.txt") == "a")
          assert(text(entries0, resourceDir + "bootstrap-jar-urls") == url)
        }
      }
      test("entries of the application kept") {
        withTempDir { dir =>
          // also in the bootstrap JAR
          val name    = "META-INF/MANIFEST.MF"
          val jar     = Files.readAllBytes(writeJar(dir.resolve("a.jar"), "a.txt" -> "a"))
          val content = "Manifest-Version: 1.0\nFrom: application\n\n"
          val dest    = dir.resolve("launcher")
          BootstrapGenerator.generate(
            params.copy(
              content = Seq(ClassLoaderContent(Seq(ClassPathEntry.Resource("a.jar", 0L, jar)))),
              extraZipEntries =
                Seq(new ZipEntry(name) -> content.getBytes(StandardCharsets.UTF_8))
            ),
            dest
          )
          assert(manifest(readZip(dest)).getValue("From") == "application")
        }
      }
    }

    test("assembly") {
      withTempDir { dir =>
        val jars = Seq(
          writeJar(
            dir.resolve("a.jar"),
            "META-INF/MANIFEST.MF" -> "Manifest-Version: 1.0\nFrom: a\n\n",
            "META-INF/services/s"  -> "a",
            "META-INF/A.SF"        -> "signature",
            "common.txt"           -> "from a",
            "é.txt"                -> "a"
          ),
          writeJar(
            dir.resolve("b.jar"),
            "META-INF/services/s" -> "b\n",
            "common.txt"          -> "from b",
            "b.txt"               -> "b",
            "stored.txt"          -> "stored"
          )
        )
        val dest = dir.resolve("assembly")
        AssemblyGenerator.generate(
          Parameters.Assembly().copy(files = jars.map(_.toFile)).withMainClass("a.Main"),
          dest
        )
        val entries = readZip(dest)
        val names   = entries.keySet
        val expected = Set(
          "META-INF/MANIFEST.MF",
          "META-INF/services/s",
          "common.txt",
          "é.txt",
          "b.txt",
          "stored.txt"
        )
        assert(names == expected)
        assert(text(entries, "META-INF/services/s") == "a\nb\n")
        assert(text(entries, "common.txt") == "from a")
        assert(text(entries, "stored.txt") == "stored")
        val attr = manifest(entries)
        assert(attr.getValue("Main-Class") == "a.Main")
        assert(attr.getValue("From") == null)
      }
    }

    test("manifest JAR") {
      withTempDir { dir =>
        val jar  = writeJar(dir.resolve("some lib.jar"), "a.txt" -> "a")
        val dest = dir.resolve("manifest.jar")
        ManifestJarGenerator.generate(Parameters.ManifestJar(Seq(jar.toFile), "a.Main"), dest)
        val attr      = manifest(readZip(dest))
        val classPath = attr.getValue("Class-Path")
        assert(attr.getValue("Main-Class") == "a.Main")
        assert(classPath.endsWith("/some%20lib.jar"))
      }
    }
  }
}
