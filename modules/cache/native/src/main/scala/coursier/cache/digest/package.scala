package coursier.cache

/** Scala Native counterpart of the JVM `digest` package object - see [[digest.MessageDigest]]. */
package object digest {

  /** Same as `java.security.MessageDigest.getInstance` */
  private[coursier] def messageDigest(algorithm: String): MessageDigest =
    MessageDigest.getInstance(algorithm)

}
