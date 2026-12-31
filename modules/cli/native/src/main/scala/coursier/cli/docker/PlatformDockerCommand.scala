package coursier.cli.docker

import coursier.cache.Cache
import coursier.docker.DockerPull
import coursier.docker.internal.PlatformDocker
import coursier.docker.vm.Vm
import coursier.util.Task

import scala.util.Properties

/** What docker commands need from the platform the CLI runs on */
object PlatformDockerCommand {

  def isTerminal(): Boolean =
    PlatformDocker.isTerminal()

  /** Exits if containers need a VM, as this launcher doesn't support these */
  def vmOpt(params: SharedVmSelectParams): Option[Vm] = {
    if (!Properties.isLinux) {
      System.err.println(
        "Containers need a virtual machine on this system, which this launcher doesn't support. " +
          "Use the JVM or GraalVM native launcher of coursier instead."
      )
      sys.exit(1)
    }
    None
  }

  // vmOpt never returns a VM
  def unpackInVm(vm: Vm, cache: Cache[Task] & Cache.HasLocation, res: DockerPull.Result): Unit =
    throw new UnsupportedOperationException("VMs are not supported by this launcher")
}
