package coursier.exec

import java.io.File
import java.util.Objects

import scala.jdk.CollectionConverters._
import scala.scalanative.libc.errno.errno
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.posix.errno.EBADF
import scala.scalanative.posix.fcntl.{F_GETFD, F_SETFD, FD_CLOEXEC, fcntl}
import scala.scalanative.posix.unistd
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Replaces the current process by another program, see the JVM class with the same name
  *
  * Unlike the JVM one, this can't run the shutdown hooks of the current process beforehand: Scala
  * Native has no way to run them short of exiting.
  */
object Execve {

  def available(): Boolean = !LinktimeInfo.isWindows

  def execve(path: String, command: Array[String]): Unit =
    execve(path, command, System.getenv())

  def execve(path: String, command: Array[String], env: java.util.Map[String, String]): Unit =
    execve(path, command, env, Array.empty[Int])

  def execve(
    path: String,
    command: Array[String],
    env: java.util.Map[String, String],
    inheritedFds: Array[Int]
  ): Unit = {
    Objects.requireNonNull(env, "env")
    val env0 = env.asScala
      .map {
        case (name, value) =>
          Objects.requireNonNull(name, "environment variable name")
          Objects.requireNonNull(value, s"value of $name")
          s"$name=$value"
      }
      .toArray
      .sorted
    execve(path, command, env0, inheritedFds)
  }

  def execve(path: String, command: Array[String], env: Array[String]): Unit =
    execve(path, command, env, Array.empty[Int])

  /** Only returns by throwing
    *
    * All file descriptors but 0, 1, 2, and `inheritedFds`, are closed when the new program starts.
    */
  def execve(
    path: String,
    command: Array[String],
    env: Array[String],
    inheritedFds: Array[Int]
  ): Unit = {
    Objects.requireNonNull(path, "path")
    checkNoNullElements(command, "command")
    checkNoNullElements(env, "env")
    Objects.requireNonNull(inheritedFds, "inheritedFds")
    if (LinktimeInfo.isWindows)
      throw new UnsupportedOperationException("execve not available on this OS")
    else {
      val inherited = inheritedFds.toSet
      for (fd <- inherited) {
        if (fd < 0)
          throw new IllegalArgumentException(s"Invalid file descriptor: $fd")
        if (fcntl(fd, F_GETFD, 0) < 0)
          throw new ErrnoException(s"fcntl $fd", errno, null)
      }
      // 0, 1, and 2 can have that flag too, if something in the current process set it
      for (fd <- inherited ++ Set(0, 1, 2))
        setCloseOnExec(fd, false)
      for (fd <- openFds() if fd > 2 && !inherited(fd))
        setCloseOnExec(fd, true)
      Zone.acquire { implicit z =>
        unistd.execve(toCString(path), cStrings(command), cStrings(env))
        // only returns on error
        throw ErrnoException.forPath("execve", path, errno)
      }
    }
  }

  private def checkNoNullElements(array: Array[String], name: String): Unit = {
    Objects.requireNonNull(array, name)
    for ((elem, idx) <- array.zipWithIndex)
      Objects.requireNonNull(elem, s"$name[$idx]")
  }

  // null-terminated array
  private def cStrings(strings: Array[String])(implicit z: Zone): Ptr[CString] = {
    val array = alloc[CString](strings.length + 1)
    for ((s, idx) <- strings.zipWithIndex)
      array(idx) = toCString(s)
    array(strings.length) = null
    array
  }

  private def setCloseOnExec(fd: Int, closeOnExec: Boolean): Unit = {
    val flags = fcntl(fd, F_GETFD, 0)
    if (flags < 0) {
      // EBADF: closed in the meantime, such as the descriptor that listed /proc/self/fd
      if (errno != EBADF)
        throw new ErrnoException(s"fcntl $fd", errno, null)
    }
    else {
      val newFlags = if (closeOnExec) flags | FD_CLOEXEC else flags & ~FD_CLOEXEC
      if (newFlags != flags && fcntl(fd, F_SETFD, newFlags) < 0 && errno != EBADF)
        throw new ErrnoException(s"fcntl $fd", errno, null)
    }
  }

  // Without /proc, we always check the descriptors below that
  private def fallbackFdLimit = 1024

  private def openFds(): Seq[Int] =
    fdsFrom("/proc/self/fd").getOrElse {
      // macOS only has the latter. It's not always complete on other systems.
      ((0 until fallbackFdLimit) ++ fdsFrom("/dev/fd").getOrElse(Nil)).distinct
    }

  private def fdsFrom(dir: String): Option[Seq[Int]] =
    Option(new File(dir).list()).map(_.toSeq.flatMap(_.toIntOption))
}
