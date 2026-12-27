package coursier.exec

import scala.scalanative.unsafe._

/** Implemented in `src/main/c/coursier_sigpipe.c` */
@extern
object Sigpipe {

  /** Has writes to closed pipes or sockets fail with an `IOException`, like on the JVM, rather than
    * kill the current process
    *
    * Meant to be called by applications rather than libraries, when they start. The programs that
    * the current process runs later on aren't affected. Does nothing on Windows.
    */
  @name("coursier_handle_sigpipe")
  def handle(): Unit = extern
}
