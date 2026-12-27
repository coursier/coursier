package coursier.cache.internal

import coursier.cache.internal.PlatformUnArchiver.ArchiverException

import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Properties

/** Checks that symbolic links extracted under `root` don't point outside of it
  *
  * Each link is checked before it's created, against what has been extracted so far. But a link
  * accepted at that point can end up outside of `root` because of a link extracted later, like
  * `sub/b -> c/../foo` followed by `sub/c -> ..`, so `checkAll` checks them all again once the
  * extraction is done, without having to walk the extracted files.
  *
  * Link targets are resolved by asking the file system whether each of their components is a
  * symbolic link, rather than by keeping track of the extracted entries, so that names are matched
  * the way the file system matches them (case-insensitive ones, Windows short names…)
  *
  * @param root0
  *   where the archive is extracted, that must exist
  */
private[cache] final class SymbolicLinkChecker(root0: Path) {

  private val root = {
    val absolute   = root0.toAbsolutePath
    val normalized = absolute.normalize
    // `a/link/..` isn't necessarily `a` if `a/link` is a symbolic link, except on Windows
    if (normalized == absolute || Properties.isWin) normalized
    else absolute.toRealPath()
  }

  // Maximum number of symbolic links followed when resolving a target, like Linux' MAXSYMLINKS
  private def maxLinks = 40

  // Links extracted so far, as entry paths relative to root
  private val links = new mutable.LinkedHashSet[Path]

  private def fail(entry: Path, target: Path, reason: String): Nothing =
    throw new ArchiverException(s"Symbolic link $entry -> $target $reason, in $root")

  // Resolves `target` relative to `dir`, both under `root`, and returns the number of symbolic
  // links followed so far, or None if it ends up outside of `root`
  private def resolve(
    entry: Path,
    dir: Path,
    target: Path,
    linkCount: Int
  ): Option[(Path, Int)] =
    if (target.isAbsolute || target.getRoot != null)
      fail(entry, target, "has an absolute target")
    else
      target.iterator().asScala.map(_.toString).foldLeft(Option((dir, linkCount))) {
        case (None, _) => None
        case (Some((current, _)), "..") if current == root =>
          None
        case (Some((current, count)), "..") =>
          Some((current.getParent, count))
        case (acc @ Some(_), "" | ".") =>
          acc
        case (Some((current, count)), name) =>
          val next = current.resolve(name)
          if (Files.isSymbolicLink(next))
            if (count >= maxLinks)
              fail(entry, target, "goes through too many symbolic links")
            else
              resolve(entry, current, Files.readSymbolicLink(next), count + 1)
          else
            Some((next, count))
      }

  // `entry` is relative to root
  private def checkLink(entry: Path, target: Path): Unit = {
    // where the directory of entry actually is, following symbolic links
    val dirOpt = resolve(entry, root, Option(entry.getParent).getOrElse(Paths.get("")), 0)
    val isInside = dirOpt.exists {
      case (dir, _) =>
        resolve(entry, dir, target, 0).nonEmpty
    }
    if (!isInside)
      fail(entry, target, "points outside of the extraction directory")
  }

  /** Where an entry is to be written, following the symbolic links extracted so far
    *
    * Fails if that's outside of `root`. The last component of `entryName` isn't followed if it's a
    * symbolic link itself.
    */
  def locate(entryName: String): Path = {
    def outside(): Nothing =
      throw new ArchiverException(s"Entry is outside of the target directory ($entryName)")
    val entry = Paths.get(entryName)
    if (entry.isAbsolute || entry.getRoot != null)
      outside()
    val parent = Option(entry.getParent).getOrElse(Paths.get(""))
    resolve(entry, root, parent, 0) match {
      case Some((dir, _)) =>
        entry.getFileName.toString match {
          case "" | "."            => dir
          case ".." if dir == root => outside()
          case ".."                => dir.getParent
          case name                => dir.resolve(name)
        }
      case None =>
        outside()
    }
  }

  /** Checks a link entry, before it's extracted
    *
    * The link is checked from where it's actually created: `a/b/../c` isn't the same as `a/c` if
    * `a/b` is a symbolic link.
    */
  def checkEntry(entryName: String, target: Path): Unit = {
    val entry = root.relativize(locate(entryName))
    checkLink(entry, target)
    links += entry
  }

  /** Checks again all the links extracted so far */
  def checkAll(): Unit =
    for (entry <- links) {
      val link = root.resolve(entry)
      // plexus-archiver doesn't create links if something already exists at their path
      if (Files.isSymbolicLink(link))
        checkLink(entry, Files.readSymbolicLink(link))
    }
}
