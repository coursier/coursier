package coursier.docker.internal

import coursier.cache.{Cache, DigestBasedCache}
import coursier.docker.DockerVm
import coursier.docker.vm.Vm
import coursier.util.Task
import io.github.alexarchambault.isterminal.IsTerminal
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

import java.io.InputStream
import java.util.UUID

/** What this module needs from the platform it runs on */
private[coursier] object PlatformDocker {

  def isTerminal(): Boolean =
    IsTerminal.isTerminal()

  def uniqueId(): String =
    UUID.randomUUID().toString

  def isEmptyTar(is: InputStream): Boolean =
    new TarArchiveInputStream(is).getNextEntry() == null

  def vmHostWorkDir(vm: Vm): os.Path =
    vm.params.hostWorkDir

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
    vm.withSession { session =>
      DockerVm.runContainer(
        workDir,
        cache,
        digestCache,
        layerFiles,
        rootFsDirName,
        runtime,
        configPath,
        vm,
        session,
        stdout,
        withUpperDirArchive
      )
    }
}
