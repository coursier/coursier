package coursier.cache.digest

import java.nio.ByteBuffer
import java.util.UUID

import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Cryptographically strong random numbers, as Scala Native has no `java.security.SecureRandom`
  *
  * These come from the same libraries as the digests, see [[MessageDigest]].
  */
private[coursier] object SecureRandom {

  def bytes(length: Int): Array[Byte] = {
    val res = new Array[Byte](length)
    if (length > 0) {
      val success =
        if (LinktimeInfo.isWindows)
          bcryptRandom.BCryptGenRandom(
            null,
            res.at(0),
            length.toUInt,
            2.toUInt // BCRYPT_USE_SYSTEM_PREFERRED_RNG
          ) >= 0
        else if (LinktimeInfo.isMac)
          commonCryptoRandom.CCRandomGenerateBytes(res.at(0), length.toCSize) == 0
        else
          libcryptoRandom.RAND_bytes(res.at(0), length) == 1
      if (!success)
        throw new RuntimeException("Cannot generate random numbers")
    }
    res
  }

  /** Same as `java.util.UUID.randomUUID`, that needs `java.security.SecureRandom` */
  def uuid(): UUID = {
    val buf = ByteBuffer.wrap(bytes(16))
    new UUID(
      (buf.getLong() & 0xffffffffffff0fffL) | 0x0000000000004000L, // version 4
      (buf.getLong() & 0x3fffffffffffffffL) | 0x8000000000000000L  // IETF variant
    )
  }

  @extern
  @link("crypto")
  private object libcryptoRandom {
    def RAND_bytes(buffer: Ptr[Byte], length: CInt): CInt = extern
  }

  /** Part of libSystem, so it needs no `@link` */
  @extern
  private object commonCryptoRandom {
    def CCRandomGenerateBytes(buffer: Ptr[Byte], length: CSize): CInt = extern
  }

  @extern
  @link("bcrypt")
  private object bcryptRandom {
    def BCryptGenRandom(
      algorithm: Ptr[Byte],
      buffer: Ptr[Byte],
      length: CUnsignedInt,
      flags: CUnsignedInt
    ): CInt = extern
  }
}
