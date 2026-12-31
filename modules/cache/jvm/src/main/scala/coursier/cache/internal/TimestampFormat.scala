package coursier.cache.internal

import java.sql.Timestamp

private[cache] object TimestampFormat {

  // not thread-safe
  private def format0 =
    new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss")

  /** Writes a time, in milliseconds since the Unix epoch, in the local time zone */
  def format(timestamp: Long): String =
    format0.format(new Timestamp(timestamp))
}
