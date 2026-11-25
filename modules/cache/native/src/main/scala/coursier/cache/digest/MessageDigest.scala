package coursier.cache.digest

import java.security.NoSuchAlgorithmException
import java.util.Locale

import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.unsafe._
import scala.scalanative.unsigned._

/** Scala Native counterpart of `java.security.MessageDigest`, restricted to what the cache needs.
  *
  * Digests are computed by the cryptographic library of the operating system: CommonCrypto on
  * macOS, BCrypt (CNG) on Windows, and OpenSSL's libcrypto elsewhere. Which one is used is decided
  * at link time, so that a binary only links against the library of its own platform.
  *
  * Like on the JVM, `digest` resets the instance, which can then be used for a new digest.
  */
abstract class MessageDigest private[digest] (algorithm: MessageDigest.Algorithm) {

  private var started = false

  /** Allocates native state for a new digest */
  protected def nativeInit(): Unit

  /** Feeds `len` bytes at `ptr` to the digest, `len` being at most [[MessageDigest.maxChunk]] */
  protected def nativeUpdate(ptr: Ptr[Byte], len: Int): Unit

  /** Writes the digest to `out`, and releases the native state */
  protected def nativeFinal(out: Ptr[Byte]): Unit

  def getAlgorithm: String = algorithm.name
  def getDigestLength: Int = algorithm.length

  def update(input: Array[Byte], offset: Int, len: Int): Unit = {
    if (input == null)
      throw new IllegalArgumentException("No input buffer given")
    if (offset < 0 || len < 0 || len > input.length - offset)
      throw new IllegalArgumentException("Bad arguments")
    if (!started) {
      nativeInit()
      started = true
    }
    var done = 0
    while (done < len) {
      val n = math.min(len - done, MessageDigest.maxChunk)
      nativeUpdate(input.at(offset + done), n)
      done += n
    }
  }

  def update(input: Array[Byte]): Unit =
    update(input, 0, input.length)

  def update(input: Byte): Unit =
    update(Array(input), 0, 1)

  def digest(): Array[Byte] = {
    if (!started)
      nativeInit()
    started = false
    val out = new Array[Byte](algorithm.length)
    nativeFinal(out.at(0))
    out
  }

  def digest(input: Array[Byte]): Array[Byte] = {
    update(input)
    digest()
  }

  override def toString: String = s"$algorithm Message Digest"
}

object MessageDigest {

  /** @param name
    *   the canonical name of the algorithm, the one the JVM uses
    * @param length
    *   length of its digests, in bytes
    */
  final case class Algorithm(name: String, length: Int)

  val MD5    = Algorithm("MD5", 16)
  val SHA1   = Algorithm("SHA-1", 20)
  val SHA256 = Algorithm("SHA-256", 32)
  val SHA384 = Algorithm("SHA-384", 48)
  val SHA512 = Algorithm("SHA-512", 64)

  private[digest] final val maxChunk = 1 << 30

  /** Same as `java.security.MessageDigest.getInstance`, for the algorithms the cache uses */
  def getInstance(algorithm: String): MessageDigest = {
    val algorithm0 = algorithm.toUpperCase(Locale.ROOT) match {
      case "MD5"                    => MD5
      case "SHA-1" | "SHA1" | "SHA" => SHA1
      case "SHA-256" | "SHA256"     => SHA256
      case "SHA-384" | "SHA384"     => SHA384
      case "SHA-512" | "SHA512"     => SHA512
      case _ =>
        throw new NoSuchAlgorithmException(s"$algorithm MessageDigest not available")
    }
    if (LinktimeInfo.isWindows) new BCryptDigest(algorithm0)
    else if (LinktimeInfo.isMac) new CommonCryptoDigest(algorithm0)
    else new OpenSslDigest(algorithm0)
  }
}

@extern
@link("crypto")
private[digest] object libcrypto {
  def EVP_MD_CTX_new(): Ptr[Byte]                                                      = extern
  def EVP_MD_CTX_free(ctx: Ptr[Byte]): Unit                                            = extern
  def EVP_md5(): Ptr[Byte]                                                             = extern
  def EVP_sha1(): Ptr[Byte]                                                            = extern
  def EVP_sha256(): Ptr[Byte]                                                          = extern
  def EVP_sha384(): Ptr[Byte]                                                          = extern
  def EVP_sha512(): Ptr[Byte]                                                          = extern
  def EVP_DigestInit_ex(ctx: Ptr[Byte], tpe: Ptr[Byte], engine: Ptr[Byte]): CInt       = extern
  def EVP_DigestUpdate(ctx: Ptr[Byte], data: Ptr[Byte], count: CSize): CInt            = extern
  def EVP_DigestFinal_ex(ctx: Ptr[Byte], md: Ptr[Byte], size: Ptr[CUnsignedInt]): CInt = extern
}

/** OpenSSL's EVP digests - available from OpenSSL 1.1.0 on, 3.x included */
private[digest] final class OpenSslDigest(algorithm: MessageDigest.Algorithm)
    extends MessageDigest(algorithm) {

  private var ctx: Ptr[Byte] = null

  private def check(res: CInt, what: String): Unit =
    if (res != 1)
      throw new RuntimeException(s"OpenSSL $what failed for ${algorithm.name}")

  protected def nativeInit(): Unit = {
    if (ctx == null) {
      ctx = libcrypto.EVP_MD_CTX_new()
      if (ctx == null)
        throw new OutOfMemoryError("EVP_MD_CTX_new")
    }
    val tpe = algorithm match {
      case MessageDigest.MD5    => libcrypto.EVP_md5()
      case MessageDigest.SHA1   => libcrypto.EVP_sha1()
      case MessageDigest.SHA256 => libcrypto.EVP_sha256()
      case MessageDigest.SHA384 => libcrypto.EVP_sha384()
      case _                    => libcrypto.EVP_sha512()
    }
    check(libcrypto.EVP_DigestInit_ex(ctx, tpe, null), "EVP_DigestInit_ex")
  }

  protected def nativeUpdate(ptr: Ptr[Byte], len: Int): Unit =
    check(libcrypto.EVP_DigestUpdate(ctx, ptr, len.toCSize), "EVP_DigestUpdate")

  protected def nativeFinal(out: Ptr[Byte]): Unit = {
    val size = stackalloc[CUnsignedInt]()
    try check(libcrypto.EVP_DigestFinal_ex(ctx, out, size), "EVP_DigestFinal_ex")
    finally {
      libcrypto.EVP_MD_CTX_free(ctx)
      ctx = null
    }
  }
}

/** CommonCrypto is part of libSystem, so it needs no `@link` */
@extern
private[digest] object commonCrypto {
  def CC_MD5_Init(ctx: Ptr[Byte]): CInt                                          = extern
  def CC_MD5_Update(ctx: Ptr[Byte], data: Ptr[Byte], len: CUnsignedInt): CInt    = extern
  def CC_MD5_Final(md: Ptr[Byte], ctx: Ptr[Byte]): CInt                          = extern
  def CC_SHA1_Init(ctx: Ptr[Byte]): CInt                                         = extern
  def CC_SHA1_Update(ctx: Ptr[Byte], data: Ptr[Byte], len: CUnsignedInt): CInt   = extern
  def CC_SHA1_Final(md: Ptr[Byte], ctx: Ptr[Byte]): CInt                         = extern
  def CC_SHA256_Init(ctx: Ptr[Byte]): CInt                                       = extern
  def CC_SHA256_Update(ctx: Ptr[Byte], data: Ptr[Byte], len: CUnsignedInt): CInt = extern
  def CC_SHA256_Final(md: Ptr[Byte], ctx: Ptr[Byte]): CInt                       = extern
  def CC_SHA384_Init(ctx: Ptr[Byte]): CInt                                       = extern
  def CC_SHA384_Update(ctx: Ptr[Byte], data: Ptr[Byte], len: CUnsignedInt): CInt = extern
  def CC_SHA384_Final(md: Ptr[Byte], ctx: Ptr[Byte]): CInt                       = extern
  def CC_SHA512_Init(ctx: Ptr[Byte]): CInt                                       = extern
  def CC_SHA512_Update(ctx: Ptr[Byte], data: Ptr[Byte], len: CUnsignedInt): CInt = extern
  def CC_SHA512_Final(md: Ptr[Byte], ctx: Ptr[Byte]): CInt                       = extern
}

/** CommonCrypto digests, on macOS
  *
  * Their contexts are plain structs, of at most 208 bytes (`CC_SHA512_CTX`), kept in a GC-managed
  * array (Scala Native's GCs don't move objects), so that there's nothing to release.
  */
private[digest] final class CommonCryptoDigest(algorithm: MessageDigest.Algorithm)
    extends MessageDigest(algorithm) {

  // Array[Long] for 8-byte alignment
  private val ctxArray       = new Array[Long](64)
  private def ctx: Ptr[Byte] = ctxArray.at(0).asInstanceOf[Ptr[Byte]]

  protected def nativeInit(): Unit =
    algorithm match {
      case MessageDigest.MD5    => commonCrypto.CC_MD5_Init(ctx)
      case MessageDigest.SHA1   => commonCrypto.CC_SHA1_Init(ctx)
      case MessageDigest.SHA256 => commonCrypto.CC_SHA256_Init(ctx)
      case MessageDigest.SHA384 => commonCrypto.CC_SHA384_Init(ctx)
      case _                    => commonCrypto.CC_SHA512_Init(ctx)
    }

  protected def nativeUpdate(ptr: Ptr[Byte], len: Int): Unit = {
    val len0 = len.toUInt
    algorithm match {
      case MessageDigest.MD5    => commonCrypto.CC_MD5_Update(ctx, ptr, len0)
      case MessageDigest.SHA1   => commonCrypto.CC_SHA1_Update(ctx, ptr, len0)
      case MessageDigest.SHA256 => commonCrypto.CC_SHA256_Update(ctx, ptr, len0)
      case MessageDigest.SHA384 => commonCrypto.CC_SHA384_Update(ctx, ptr, len0)
      case _                    => commonCrypto.CC_SHA512_Update(ctx, ptr, len0)
    }
  }

  protected def nativeFinal(out: Ptr[Byte]): Unit =
    algorithm match {
      case MessageDigest.MD5    => commonCrypto.CC_MD5_Final(out, ctx)
      case MessageDigest.SHA1   => commonCrypto.CC_SHA1_Final(out, ctx)
      case MessageDigest.SHA256 => commonCrypto.CC_SHA256_Final(out, ctx)
      case MessageDigest.SHA384 => commonCrypto.CC_SHA384_Final(out, ctx)
      case _                    => commonCrypto.CC_SHA512_Final(out, ctx)
    }
}

@extern
@link("bcrypt")
private[digest] object bcrypt {
  def BCryptOpenAlgorithmProvider(
    algorithm: Ptr[Ptr[Byte]],
    algId: Ptr[CChar16],
    implementation: Ptr[CChar16],
    flags: CUnsignedInt
  ): CInt = extern
  def BCryptCreateHash(
    algorithm: Ptr[Byte],
    hash: Ptr[Ptr[Byte]],
    hashObject: Ptr[Byte],
    hashObjectLength: CUnsignedInt,
    secret: Ptr[Byte],
    secretLength: CUnsignedInt,
    flags: CUnsignedInt
  ): CInt = extern
  def BCryptHashData(
    hash: Ptr[Byte],
    input: Ptr[Byte],
    inputLength: CUnsignedInt,
    flags: CUnsignedInt
  ): CInt = extern
  def BCryptFinishHash(
    hash: Ptr[Byte],
    output: Ptr[Byte],
    outputLength: CUnsignedInt,
    flags: CUnsignedInt
  ): CInt = extern
  def BCryptDestroyHash(hash: Ptr[Byte]): CInt = extern
}

/** BCrypt (CNG) digests, on Windows */
private[digest] final class BCryptDigest(algorithm: MessageDigest.Algorithm)
    extends MessageDigest(algorithm) {

  private var hash: Ptr[Byte] = null

  private def check(status: CInt, what: String): Unit =
    if (status < 0) // failure NTSTATUS values have their high bit set
      throw new RuntimeException(
        s"$what failed for ${algorithm.name} (NTSTATUS 0x${Integer.toHexString(status)})"
      )

  protected def nativeInit(): Unit = {
    if (hash != null) {
      bcrypt.BCryptDestroyHash(hash)
      hash = null
    }
    val handle = stackalloc[Ptr[Byte]]()
    // With no hash object buffer, BCrypt allocates and frees it itself (Windows 7 and later)
    check(
      bcrypt.BCryptCreateHash(
        BCryptDigest.provider(algorithm),
        handle,
        null,
        0.toUInt,
        null,
        0.toUInt,
        0.toUInt
      ),
      "BCryptCreateHash"
    )
    hash = !handle
  }

  protected def nativeUpdate(ptr: Ptr[Byte], len: Int): Unit =
    check(bcrypt.BCryptHashData(hash, ptr, len.toUInt, 0.toUInt), "BCryptHashData")

  protected def nativeFinal(out: Ptr[Byte]): Unit =
    try
      check(
        bcrypt.BCryptFinishHash(hash, out, algorithm.length.toUInt, 0.toUInt),
        "BCryptFinishHash"
      )
    finally {
      bcrypt.BCryptDestroyHash(hash)
      hash = null
    }
}

private[digest] object BCryptDigest {

  private val lock      = new Object
  private var providers = Map.empty[MessageDigest.Algorithm, Ptr[Byte]]

  /** Algorithm providers can be shared between threads, so they're opened once, and kept */
  def provider(algorithm: MessageDigest.Algorithm): Ptr[Byte] = lock.synchronized {
    providers.getOrElse(
      algorithm, {
        val id = algorithm match {
          case MessageDigest.MD5    => "MD5"
          case MessageDigest.SHA1   => "SHA1"
          case MessageDigest.SHA256 => "SHA256"
          case MessageDigest.SHA384 => "SHA384"
          case _                    => "SHA512"
        }
        val handle = stackalloc[Ptr[Byte]]()
        val status = Zone.acquire { implicit z =>
          bcrypt.BCryptOpenAlgorithmProvider(handle, toCWideStringUTF16LE(id), null, 0.toUInt)
        }
        if (status < 0)
          throw new RuntimeException(
            s"BCryptOpenAlgorithmProvider failed for ${algorithm.name} " +
              s"(NTSTATUS 0x${Integer.toHexString(status)})"
          )
        providers += algorithm -> !handle
        !handle
      }
    )
  }
}
