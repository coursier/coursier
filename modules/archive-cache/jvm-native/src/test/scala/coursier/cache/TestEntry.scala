package coursier.cache

import java.nio.charset.StandardCharsets

/** Entry of the archives written by the tests, see `TestArchives` */
final case class TestEntry(
  name: String,
  content: Array[Byte],
  // the content is the target of the link if so
  isSymbolicLink: Boolean = false,
  mode: Option[Int] = None
)

object TestEntry {
  def apply(name: String, content: String): TestEntry =
    TestEntry(name, content.getBytes(StandardCharsets.UTF_8))
  def link(name: String, target: String): TestEntry =
    link(name, target.getBytes(StandardCharsets.UTF_8))
  def link(name: String, target: Array[Byte]): TestEntry =
    TestEntry(name, target, isSymbolicLink = true)
}
