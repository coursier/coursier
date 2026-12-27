package coursier.docker.internal

import coursier.cache.{Cache, DigestBasedCache}
import coursier.cache.digest.SecureRandom
import coursier.docker.vm.Vm
import coursier.paths.Util
import coursier.util.Task

import java.io.InputStream

/** What this module needs from the platform it runs on
  *
  * There are no VMs here, as those are handled with JVM-only libraries. No [[Vm]] can be created,
  * so that the methods accepting some can't be called.
  */
private[coursier] object PlatformDocker {

  def isTerminal(): Boolean =
    Util.isTerminal()

  def uniqueId(): String =
    SecureRandom.uuid().toString

  private def noVm(): Nothing =
    throw new UnsupportedOperationException("VMs are not supported by this launcher")

  // only used on archives coming from VMs
  def isEmptyTar(is: InputStream): Boolean =
    noVm()

  def vmHostWorkDir(vm: Vm): os.Path =
    noVm()

  def runContainer(
    vm: Vm,
    workDir: os.Path,
    cache: Cache[Task] with Cache.HasLocation,
    digestCache: DigestBasedCache[Task],
    layerFiles: Seq[os.Path],
    rootFsDirName: String,
    runtime: os.Path,
    configPath: os.Path,
    stdout: os.ProcessOutput,
    withUpperDirArchive: Option[os.Path => Unit]
  ): os.CommandResult =
    noVm()
}
