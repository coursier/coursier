package coursier.cli.docker

import coursier.cache.Cache
import coursier.docker.{DockerPull, DockerVm}
import coursier.docker.internal.PlatformDocker
import coursier.docker.vm.Vm
import coursier.util.Task

import scala.util.Properties

/** What docker commands need from the platform the CLI runs on */
object PlatformDockerCommand {

  def isTerminal(): Boolean =
    PlatformDocker.isTerminal()

  /** The VM that containers should run in, if they need one */
  def vmOpt(params: SharedVmSelectParams): Option[Vm] =
    if (Properties.isLinux) None
    else Some(Vm.readFrom(Vm.defaultVmDir(), params.id))

  /** Unpacks the layers of an image in a VM */
  def unpackInVm(vm: Vm, cache: Cache[Task] & Cache.HasLocation, res: DockerPull.Result): Unit =
    vm.withSession { session =>
      DockerVm.pullContainer(
        vm.params.hostWorkDir,
        cache,
        res.layerFiles.map(os.Path(_)),
        vm,
        session
      )
    }
}
