package coursier.cache.internal

private[cache] object TimestampFormat {

  /** Writes a time, in milliseconds since the Unix epoch, in the local time zone */
  def format(timestamp: Long): String =
    Console.formatTime(Math.floorDiv(timestamp, 1000L))
}
