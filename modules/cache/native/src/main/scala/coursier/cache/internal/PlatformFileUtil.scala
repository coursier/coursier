package coursier.cache.internal

import java.nio.file.{Files, NoSuchFileException, Path}

import scala.scalanative.meta.LinktimeInfo

private[coursier] object PlatformFileUtil {

  /** Whether `e` says that the file at `path` doesn't exist
    *
    * On Windows, Scala Native's javalib reports a file that can't be opened because it doesn't
    * exist as a plain `IOException` (it maps the Windows error to `NoSuchFileException` only in
    * some code paths), so the file is checked for directly.
    */
  def isNoSuchFile(e: Throwable, path: Path): Boolean =
    e match {
      case _: NoSuchFileException => true
      case _: java.io.IOException =>
        if (LinktimeInfo.isWindows) !Files.exists(path)
        else false
      case _ => false
    }

  /** Scala Native's javalib has no `AtomicMoveNotSupportedException`, and its `Files.move` reports
    * a filesystem that cannot move atomically as a plain `IOException`. Falling back to a
    * non-atomic move on any of those is fine - if the move is genuinely impossible, the fallback
    * fails too, and that failure propagates.
    */
  def atomicMoveNotSupported: PartialFunction[Throwable, Unit] = {
    case _: java.io.IOException =>
  }

}
