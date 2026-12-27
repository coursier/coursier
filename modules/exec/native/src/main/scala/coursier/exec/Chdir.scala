package coursier.exec

import java.util.Objects

import scala.scalanative.libc.errno.errno
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe._

/** Changes the working directory of the current process, see the JVM class with the same name */
object Chdir {

  def available(): Boolean = !LinktimeInfo.isWindows

  def chdir(path: String): Unit = {
    Objects.requireNonNull(path, "path")
    if (LinktimeInfo.isWindows)
      throw new UnsupportedOperationException("chdir not available on this OS")
    else
      Zone.acquire { implicit z =>
        if (unistd.chdir(toCString(path)) != 0)
          throw ErrnoException.forPath("chdir", path, errno)
      }
  }
}
