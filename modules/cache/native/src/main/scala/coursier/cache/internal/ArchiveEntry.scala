package coursier.cache.internal

import java.io.InputStream

/** An entry of an archive
  *
  * @param size
  *   uncompressed size, as written in the archive: it can't be trusted
  * @param lastModified
  *   in milliseconds since the Unix epoch
  * @param mode
  *   Unix permissions, if the archive has some
  */
private[coursier] final case class ArchiveEntry(
  name: String,
  kind: ArchiveEntry.Kind,
  size: Option[Long],
  lastModified: Option[Long],
  mode: Option[Int]
)

private[coursier] object ArchiveEntry {
  sealed abstract class Kind extends Product with Serializable

  case object Directory extends Kind

  /** @param content
    *   can only be read before the next entry is read from the archive, and only once
    */
  final case class RegularFile(content: () => InputStream) extends Kind

  final case class SymbolicLink(target: String) extends Kind

  /** @param target
    *   name of a former entry of the archive
    */
  final case class HardLink(target: String) extends Kind

  /** Device, FIFO… */
  final case class Unsupported(description: String) extends Kind
}
