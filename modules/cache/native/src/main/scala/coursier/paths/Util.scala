package coursier.paths

import java.nio.file.{FileAlreadyExistsException, Files, Path}
import java.util.{LinkedHashMap, Map => JMap, Properties}
import java.util.regex.Pattern

import scala.annotation.tailrec
import scala.jdk.CollectionConverters._

/** Scala Native counterpart of the `coursier.paths.Util` Java class of the `paths` module.
  *
  * Only the subset the cache module needs is implemented. `paths` is a Java module, and Scala
  * Native cannot compile Java sources, hence this re-implementation.
  */
object Util {

  // Same as the JVM one, that Scala Native can't parse: it doesn't support quoting brackets with
  // Pattern.quote in character classes
  private val propertyRegex = Pattern.compile("\\$\\{[^\\{\\[\\(\\)\\]\\}]*\\}")

  @tailrec
  private[coursier] def substituteProperties(
    value: String,
    getProperty: String => Option[String]
  ): String = {
    val matcher = propertyRegex.matcher(value)
    if (matcher.find()) {
      val start    = matcher.start()
      val end      = matcher.end()
      val subValue = getProperty(value.substring(start + 2, end - 1)).getOrElse("")
      substituteProperties(
        value.substring(0, start) + subValue + value.substring(end),
        getProperty
      )
    }
    else
      value
  }

  def expandProperties(
    systemProperties: Properties,
    properties: JMap[String, String]
  ): JMap[String, String] = {

    val kept = properties.asScala.toVector.flatMap {
      case (key, value) =>
        val key0 = key.stripSuffix("?")
        if (key.endsWith("?") && systemProperties.getProperty(key0) != null) Nil
        else Seq(key0 -> value)
    }
    val (dynamic, static) = kept.partition {
      case (_, value) => propertyRegex.matcher(value).find()
    }

    // several keys can become the same without their question mark: the last value wins
    val dynamic0 = new LinkedHashMap[String, String]
    for ((key, value) <- dynamic)
      dynamic0.put(key, value)

    val resolved = new LinkedHashMap[String, String]
    for ((key, value) <- static)
      resolved.put(key, value)

    // like on the JVM, those can also reference the dynamic properties that precede them
    for ((key, value) <- dynamic0.asScala) {
      val value0 = substituteProperties(
        value,
        name => Option(resolved.get(name)).orElse(Option(systemProperties.getProperty(name)))
      )
      resolved.put(key, value0)
    }

    resolved
  }

  def createDirectories(path: Path): Unit =
    try Files.createDirectories(path)
    catch {
      case ex: FileAlreadyExistsException =>
        // see https://bugs.openjdk.java.net/browse/JDK-8130464
        if (!Files.isDirectory(path))
          throw ex
    }

  /** Deletes the file at `path` if it is a symbolic link.
    *
    * Meant to be called before opening a file of the cache that coursier writes to (temporary
    * files, lock files, …), so that a symbolic link planted there by someone else having write
    * access to the cache is removed (deleting a link leaves its target alone) rather than followed.
    */
  def deleteIfSymbolicLink(path: Path): Unit =
    if (Files.isSymbolicLink(path))
      Files.deleteIfExists(path)

  private def envEnabled(value: String): Option[Boolean] =
    value.toLowerCase(java.util.Locale.ROOT) match {
      case "true" | "enable" | "1"   => Some(true)
      case "false" | "disable" | "0" => Some(false)
      case _                         => None
    }

  private lazy val useColorOutput0: Boolean =
    if (System.getenv("INSIDE_EMACS") != null) false
    else
      Option(System.getenv("COURSIER_PROGRESS")).flatMap(envEnabled)
        .getOrElse(System.getenv("COURSIER_NO_TERM") == null)

  def useColorOutput(): Boolean = useColorOutput0

  private lazy val useAnsiOutput0: Boolean =
    Terminal.isTerminal &&
    System.getenv("INSIDE_EMACS") == null &&
    System.getenv("CI") == null &&
    Option(System.getenv("COURSIER_PROGRESS")).flatMap(envEnabled)
      .getOrElse(System.getenv("COURSIER_NO_TERM") == null)

  def useAnsiOutput(): Boolean = useAnsiOutput0

  /** Whether to call the Windows API directly, rather than going through PowerShell
    *
    * No JNI involved here, but this can be disabled the same way as on the JVM, with
    * `COURSIER_JNI=false` or `-Dcoursier.jni=false`.
    */
  def useJni(): Boolean =
    scala.scalanative.meta.LinktimeInfo.isWindows && {
      val value = Option(System.getenv("COURSIER_JNI")).filter(_.nonEmpty)
        .getOrElse(System.getProperty("coursier.jni", ""))
      !value.equalsIgnoreCase("false")
    }

  def useJni(beforeJni: Runnable): Boolean = useJni()

  /** Whether the standard output is a terminal */
  private[coursier] def isTerminal(): Boolean = Terminal.isTerminal

  private object Terminal {
    import scala.scalanative.meta.LinktimeInfo
    import scala.scalanative.posix.unistd
    def isTerminal: Boolean =
      if (LinktimeInfo.isWindows) ucrt._isatty(1) != 0
      else unistd.isatty(1) == 1
  }

  @scala.scalanative.unsafe.extern
  private object ucrt {
    def _isatty(fd: scala.scalanative.unsafe.CInt): scala.scalanative.unsafe.CInt =
      scala.scalanative.unsafe.extern
  }
}
