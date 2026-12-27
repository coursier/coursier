package coursier.cache.internal

import java.io.InputStream

private[coursier] object PlatformGzip {

  /** Decompresses a gzip stream */
  def inputStream(is: InputStream, bufferSize: Int): InputStream =
    new GzipReader(is, bufferSize)
}
