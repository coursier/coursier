package coursier.exec

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters._
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.sys.stat
import scala.scalanative.unsigned._
import scala.util.Try

/** Reads the umask of the current process, see the JVM class with the same name */
object Umask {

  private def octal(s: String): Int = Integer.parseInt(s, 8)

  def available(): Boolean = !LinktimeInfo.isWindows

  /** Sets the umask of the current process, and returns the previous one */
  def umask(mask: Int): Int =
    if (LinktimeInfo.isWindows)
      throw new UnsupportedOperationException("umask not available on this OS")
    else
      stat.umask(mask.toUInt).toInt & octal("777")

  // Linux >= 4.7 lists the umask in /proc/self/status, as an octal 'Umask:' line
  private def fromProcStatus(): Option[Int] = {
    val status = Paths.get("/proc/self/status")
    if (Files.isRegularFile(status))
      Try {
        Files.readAllLines(status, StandardCharsets.UTF_8).asScala.collectFirst {
          case line if line.startsWith("Umask:") =>
            octal(line.stripPrefix("Umask:").trim) & octal("777")
        }
      }.toOption.flatten
    else
      None
  }

  /** Returns the umask of the current process
    *
    * Where it can't be read from /proc, this sets it to a restrictive value then restores it, so
    * callers should call this once and keep the result.
    */
  def get(): Int = synchronized {
    if (!available())
      throw new UnsupportedOperationException("umask not available on this OS")
    fromProcStatus().getOrElse {
      // 077 rather than 0, so that files created by other threads in between end up more
      // restrictive than intended, rather than readable or writable by everyone
      val current = umask(octal("077"))
      umask(current)
      current
    }
  }
}
