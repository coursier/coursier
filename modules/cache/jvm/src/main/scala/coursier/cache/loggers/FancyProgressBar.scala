package coursier.cache.loggers

import ProgressBarRefreshDisplay.byteCount

private[loggers] final class FancyProgressBar extends ProgressBarRefreshDisplay((), ()) {
  private[loggers] override def status(info: RefreshInfo, done: Boolean, width: Int): String =
    info match {
      case d: RefreshInfo.DownloadInfo => FancyProgressBar.render(d, done, width)
      case _                           => super.status(info, done, width).take(width)
    }
}

private[loggers] object FancyProgressBar {
  def supported(env: Map[String, String]): Boolean =
    !env.contains("NO_COLOR") && !env.get("TERM").contains("dumb") &&
    env.get("COLORTERM").exists(v => v.equalsIgnoreCase("truecolor") || v.equalsIgnoreCase("24bit"))

  private val reset = "\u001b[0m"
  private val cyan  = "\u001b[38;2;40;200;224m"
  private val mint  = "\u001b[38;2;32;200;145m"
  private val coral = "\u001b[38;2;250;94;115m"
  private val muted = "\u001b[38;2;108;128;156m"
  private val gradient = Vector.tabulate(40) { i =>
    s"\u001b[38;2;${168 - i * 3};${100 + i * 3};250m"
  }

  def render(d: RefreshInfo.DownloadInfo, done: Boolean, width: Int): String = {
    val failed = done && !d.success
    val fraction =
      if (done && d.success) Some(1.0)
      else d.fraction.filter(_ => d.length.exists(_ > 0)).map(_.max(0.0).min(1.0))
    val accent = if (failed) coral else if (done) mint else cyan
    val label =
      if (failed) "failed"
      else if (!done && d.watching) " watch"
      else fraction.fold("  ↓   ")(f => f"${100 * f}%5.1f%%")
    val reserved = if (width >= 50) 26 else if (width >= 36) 12 else 0
    val details =
      if (reserved == 0) ""
      else {
        val size = f"  ${byteCount(d.downloaded)}%10s"
        if (reserved == 12) size
        else size + d.rate().fold("")(r => f"  ${byteCount(r.toLong)}%10s/s")
      }
    val cells  = (width - 10 - reserved).min(gradient.length)
    val prefix = accent + label.take(width) + reset
    if (cells < 4) prefix
    else {
      val units = (fraction.getOrElse(0.0) * cells * 8).toInt
      val bar   = new StringBuilder
      for (i <- 0 until cells) {
        val n = (units - 8 * i).min(8)
        if (n > 0)
          bar.append(gradient(i * gradient.length / cells)).append(" ▏▎▍▌▋▊▉█".charAt(n))
        else if (fraction.isEmpty && !done && i == (d.downloaded / 8192 % cells).toInt)
          bar.append(cyan).append('◆')
        else bar.append(muted).append('─')
      }
      prefix + "  " + bar.toString + reset + details
    }
  }
}
