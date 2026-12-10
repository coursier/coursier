package coursier.core

import coursier.version.{Version => Version0}

/** Maven's snapshot versions, like 1.0-SNAPSHOT, and timestamped ones, like 1.0-20240101.123456-1
  */
private[coursier] object SnapshotVersions {

  val Timestamp = "(.*-)?[0-9]{8}\\.[0-9]{6}-[0-9]+".r

  def isSnapshot(version: Version0): Boolean =
    version.repr.endsWith("SNAPSHOT") || Timestamp.pattern.matcher(version.repr).matches()
}
