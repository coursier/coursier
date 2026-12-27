package coursier.docker.vm

/** VMs, that running containers needs on macOS and Windows, are only supported on the JVM
  *
  * This only exists so that sources shared with the JVM can accept optional VMs.
  */
sealed abstract class Vm
