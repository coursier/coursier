package coursier.exec

import java.io.FileNotFoundException

import scala.scalanative.libc.string.strerror
import scala.scalanative.posix.errno.{ENOENT, ENOTDIR}
import scala.scalanative.unsafe._

/** Thrown when a system call fails, see the JVM class with the same name */
class ErrnoException(operation: String, errno: Int, cause: Throwable)
    extends Exception(ErrnoException.message(operation, errno), cause) {

  def this(errno: Int, cause: Throwable) = this(null, errno, cause)
  def this(errno: Int) = this(null, errno, null)

  /** The value of `errno` after the failed system call */
  def value(): Int = errno
}

object ErrnoException {

  private def message(operation: String, errno: Int): String = {
    val error = s"${fromCString(strerror(errno))} (errno $errno)"
    if (operation == null) error else s"$operation: $error"
  }

  private[exec] def forPath(operation: String, path: String, errno: Int): ErrnoException = {
    val cause =
      if (errno == ENOENT || errno == ENOTDIR) new FileNotFoundException(path)
      else null
    new ErrnoException(s"$operation $path", errno, cause)
  }
}
