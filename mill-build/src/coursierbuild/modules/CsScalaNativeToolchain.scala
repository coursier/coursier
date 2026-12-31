package coursierbuild.modules

import mill._, mill.api.BuildCtx, mill.scalanativelib._

/** Lets the Scala Native modules be linked for Windows with an
  * [llvm-mingw](https://github.com/mstorsjo/llvm-mingw) toolchain, from any OS.
  *
  * When `COURSIER_MINGW_TOOLCHAIN` points at an llvm-mingw toolchain, Scala Native targets
  * `x86_64-w64-windows-gnu` with its `clang`, and the binaries it links are Windows executables
  * that only depend on system DLLs. Scala Native decides what platform it targets from the target
  * triple, not from the host, so the Windows sides of link-time conditions
  * (`LinktimeInfo.isWindows`) are the ones linked then, even from Linux or macOS.
  *
  * Scala Native's `java.util.zip` needs zlib, that MinGW doesn't ship. `COURSIER_MINGW_PREFIX` can
  * point at a directory with it in `include` and `lib`, like the `ucrt64` directory of MSYS2's
  * `mingw-w64-ucrt-x86_64-zlib` package, or at an MSYS2 UCRT64 installation.
  *
  * `core.native` needs libxml2, and libiconv along with it, that `COURSIER_MINGW_PREFIX` needs to
  * have too (`mingw-w64-ucrt-x86_64-{libxml2,libiconv}`).
  *
  * `cache.native` needs libarchive, and the libraries it relies on
  * (`mingw-w64-ucrt-x86_64-libarchive` and its dependencies).
  *
  * The CI builds the Windows binaries that way, on Windows. Locally, the binaries linked from Linux
  * can be run under Wine, see [[CsScalaNativeTests]].
  */
trait CsScalaNativeToolchain extends ScalaNativeModule {

  // Mill puts external dependencies first in class paths. We want the classes of our own modules to be
  // picked over those of external dependencies, so that util.native can override one of
  // jsoniter-scala, see ByteArrayAccess.scala there.
  def runClasspath = Task {
    val (fromModules, external) = super.runClasspath().partition(ref => os.isDir(ref.path))
    fromModules ++ external
  }

  def mingwToolchain: T[Option[String]] = Task.Input {
    Task.env.get("COURSIER_MINGW_TOOLCHAIN").filter(_.nonEmpty)
  }

  def mingwPrefix: T[Option[String]] = Task.Input {
    Task.env.get("COURSIER_MINGW_PREFIX").filter(_.nonEmpty)
  }

  private def mingwPrefixDir(name: String) = Task.Anon {
    mingwPrefix().map(dir => (os.Path(dir, BuildCtx.workspaceRoot) / name).toString)
  }

  private def mingwBin(name: String) = Task.Anon {
    mingwToolchain().map { dir =>
      // the toolchain is outside of the workspace, and an input of nothing else
      BuildCtx.withFilesystemCheckerDisabled {
        val exe = if (scala.util.Properties.isWin) name + ".exe" else name
        PathRef(os.Path(dir, BuildCtx.workspaceRoot) / "bin" / exe, quick = true)
      }
    }
  }

  def nativeTarget = Task {
    if (mingwToolchain().nonEmpty) Some("x86_64-w64-windows-gnu")
    else super.nativeTarget()
  }
  def nativeClang = Task {
    mingwBin("x86_64-w64-mingw32-clang")().getOrElse(super.nativeClang())
  }
  def nativeClangPP = Task {
    mingwBin("x86_64-w64-mingw32-clang++")().getOrElse(super.nativeClangPP())
  }
  def nativeCompileOptions = Task {
    // The GC of Scala Native defines its own pid_t on Windows (an int), that clashes with
    // MinGW's (a 64-bit integer). _PID_T_ is the include guard of MinGW's. (-DNO_OLDNAMES, that
    // Scala Native passes for MSYS targets, also works, but it hides off_t too, that zlib needs.)
    if (mingwToolchain().nonEmpty)
      super.nativeCompileOptions() ++ Seq("-D_PID_T_") ++
        mingwPrefixDir("include")().map("-I" + _).toSeq
    else super.nativeCompileOptions()
  }
  def nativeLinkingOptions = Task {
    // -static links libc++ and libunwind in, so that the binaries only depend on system DLLs.
    // On Windows, Scala Native leaves it to its users to link zlib, whose name varies there.
    if (mingwToolchain().nonEmpty)
      super.nativeLinkingOptions() ++ Seq("-static") ++
        mingwPrefixDir("lib")().map("-L" + _).toSeq ++
        Seq("-lz") ++
        // what the static libxml2 needs
        Seq("-liconv", "-lbcrypt") ++
        // what the static libarchive needs
        Seq("-lbz2", "-llzma", "-lb2", "-llz4", "-lzstd", "-lpcre2-posix", "-lpcre2-8") ++
        Seq("-lxmllite", "-luuid", "-lgdi32", "-lcrypt32", "-lws2_32")
    else super.nativeLinkingOptions()
  }
}
