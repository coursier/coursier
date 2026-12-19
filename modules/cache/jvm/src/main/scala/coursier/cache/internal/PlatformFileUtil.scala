package coursier.cache.internal

private[coursier] object PlatformFileUtil {

  /** Matches the failure a `Files.move(…, ATOMIC_MOVE)` reports when the filesystem cannot do it.
    */
  /** Whether `e` says that the file at `path` doesn't exist */
  def isNoSuchFile(e: Throwable, path: java.nio.file.Path): Boolean =
    e match {
      case _: java.nio.file.NoSuchFileException => true
      case _                                    => false
    }

  def atomicMoveNotSupported: PartialFunction[Throwable, Unit] = {
    case _: java.nio.file.AtomicMoveNotSupportedException =>
  }

}
