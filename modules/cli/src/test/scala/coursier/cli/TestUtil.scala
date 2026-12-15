package coursier.cli

import java.io.{File, FileWriter}
import java.nio.file.Files

import coursier.Repositories
import coursier.util.StringInterpolators._
import scala.util.control.NonFatal

object TestUtil {

  /** `url` relative to Maven Central, when it points to it
    *
    * When `CI` is set, the default repositories have the Google Cloud Storage mirror of Maven
    * Central before Maven Central itself (see `Repositories.hardCodedDefaultRepositories`). Which
    * of the two an artifact comes from then depends on the cache content, as files already in the
    * cache are looked for in all repositories first, so both are accepted then.
    */
  def centralRelativePath(url: String): String = {
    val roots =
      if (System.getenv("CI") == null) Seq(Repositories.central.root)
      else Seq(Repositories.central.root, Repositories.centralGcs.root)
    roots
      .map(_ + "/")
      .collectFirst { case root if url.startsWith(root) => url.stripPrefix(root) }
      .getOrElse(url)
  }

  def withFile(
    content: String = "",
    fileName: String = "hello",
    suffix: String = "world"
  )(testCode: (File, FileWriter) => Any): Unit = {
    val file   = File.createTempFile(fileName, suffix) // create the fixture
    val writer = new FileWriter(file)
    writer.write(content)
    writer.flush()
    try testCode(file, writer) // "loan" the fixture to the test
    finally {
      writer.close()
      file.delete()
    }
  }

  def withTempDir[T](testCode: File => T): T =
    withTempDir("coursier-cli-test")(testCode)

  def withTempDir[T](prefix: String)(testCode: File => T): T = {
    val dir = Files.createTempDirectory(prefix).toFile
    try testCode(dir)
    finally cleanDir(dir)
  }

  def cleanDir(tmpDir: File): Unit = {
    def delete(f: File): Boolean =
      if (f.isDirectory) {
        val removedContent =
          Option(f.listFiles()).toSeq.flatten.map(delete).forall(x => x)
        val removedDir = f.delete()

        removedContent && removedDir
      }
      else
        f.delete()

    if (!delete(tmpDir))
      Console.err.println(
        s"Warning: unable to remove temporary directory $tmpDir"
      )
  }

  def mayThrow[T](f: => T): T =
    try f
    catch {
      case NonFatal(e) =>
        throw new Exception(e)
    }
}
