package coursier.cache

/** The message digests the cache computes checksums with.
  *
  * On the JVM, these are plain aliases for `java.security.MessageDigest`, so signatures mentioning
  * them are unchanged - both at the source and at the bytecode level. Scala Native has no
  * `MessageDigest` in its javalib, so it provides its own implementation under the same name,
  * backed by the cryptographic library of the operating system.
  */
package object digest {

  type MessageDigest = java.security.MessageDigest

  /** Same as `java.security.MessageDigest.getInstance` */
  private[coursier] def messageDigest(algorithm: String): MessageDigest =
    java.security.MessageDigest.getInstance(algorithm)

}
