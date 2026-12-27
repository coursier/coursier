package coursier.cache.internal

/** Has the `ZipFile` to use in sources shared with Scala Native */
package object zip {
  private[coursier] type ZipFile = java.util.zip.ZipFile
}
