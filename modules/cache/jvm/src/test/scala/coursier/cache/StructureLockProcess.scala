package coursier.cache

import java.nio.file.{FileAlreadyExistsException, Files, Paths}

/** Takes the structure lock of a cache many times in a row, checking that nobody else has it
  *
  * Run by `StructureLockProcessTests`, in several processes at once.
  */
object StructureLockProcess {
  def main(args: Array[String]): Unit = {
    val Array(cache, marker, count) = args
    val cachePath                   = Paths.get(cache)
    val markerPath                  = Paths.get(marker)
    var overlaps                    = 0
    for (_ <- 0 until count.toInt)
      CacheLocks.withStructureLock(cachePath) {
        try {
          Files.createFile(markerPath)
          Thread.sleep(1L)
          Files.deleteIfExists(markerPath)
        }
        catch {
          case _: FileAlreadyExistsException =>
            overlaps += 1
        }
      }
    if (overlaps > 0) {
      System.err.println(s"Someone else had the lock $overlaps time(s)")
      sys.exit(1)
    }
  }
}
