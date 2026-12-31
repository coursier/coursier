package coursier.jvm

import dataclass.{data, since}

import coursier.cache.ArchiveType
import coursier.version.Version

@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class JvmIndexEntry(
  os: String,
  architecture: String,
  name: String,
  version0: Version,
  archiveType: ArchiveType,
  url: String,
  /** Checksums of the archive at `url`, keyed by checksum type, like `sha256` or `sha1`
    *
    * Values are hex-encoded. These come from the indices with checksums (`indices-v2` in
    * coursier/jvm-index), and are empty for the other indices.
    */
  @since
  checksums: Map[String, String] = Map.empty
) {
  @deprecated("Use the override accepting a coursier.version.Version instead", "2.1.28")
  def this(
    os: String,
    architecture: String,
    name: String,
    version: String,
    archiveType: ArchiveType,
    url: String,
    checksums: Map[String, String]
  ) =
    this(os, architecture, name, Version(version), archiveType, url, checksums)
  @deprecated("Use the override accepting a coursier.version.Version instead", "2.1.28")
  def this(
    os: String,
    architecture: String,
    name: String,
    version: String,
    archiveType: ArchiveType,
    url: String
  ) =
    this(os, architecture, name, Version(version), archiveType, url, Map.empty[String, String])

  @deprecated("Use version0 instead", "2.1.28")
  def version: String = version0.asString

  @deprecated("Use withVersion0 instead", "2.1.28")
  def withVersion(newVersion: String): JvmIndexEntry =
    if (newVersion == version) this
    else copy(version0 = Version(newVersion))

  def id: String =
    s"$name@${version0.asString}"
}

object JvmIndexEntry {
  @deprecated("Use the override accepting a coursier.version.Version instead", "2.1.28")
  def apply(
    os: String,
    architecture: String,
    name: String,
    version: String,
    archiveType: ArchiveType,
    url: String,
    checksums: Map[String, String]
  ): JvmIndexEntry =
    JvmIndexEntry(os, architecture, name, Version(version), archiveType, url, checksums)
  @deprecated("Use the override accepting a coursier.version.Version instead", "2.1.28")
  def apply(
    os: String,
    architecture: String,
    name: String,
    version: String,
    archiveType: ArchiveType,
    url: String
  ): JvmIndexEntry =
    JvmIndexEntry(os, architecture, name, Version(version), archiveType, url)
}
