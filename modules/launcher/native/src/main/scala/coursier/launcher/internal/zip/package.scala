package coursier.launcher.internal

/** Has the `ZipFile` to use in sources shared by the JVM and Scala Native */
package object zip {
  private[coursier] type ZipFile = coursier.cache.internal.zip.ZipFile
}
