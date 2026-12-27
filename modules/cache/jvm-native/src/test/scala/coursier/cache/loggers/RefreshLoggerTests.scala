package coursier.cache.loggers

import java.io.{ByteArrayOutputStream, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{Executors, TimeUnit}

import coursier.util.Artifact
import utest._

object RefreshLoggerTests extends TestSuite {

  val tests = Tests {
    test("concurrent downloads") {
      val threadCount = 8
      val urls =
        (1 to threadCount).map(t => (1 to 500).map(i => s"https://repo.example.com/$t/$i"))

      val baos = new ByteArrayOutputStream
      val logger = RefreshLogger.create(
        new OutputStreamWriter(baos, StandardCharsets.UTF_8),
        new FallbackRefreshDisplay
      )
      val pool = Executors.newFixedThreadPool(threadCount)
      logger.init(None)
      try {
        val futures = urls.map { urls0 =>
          pool.submit[Unit] { () =>
            for (url <- urls0) {
              logger.downloadingArtifact(url, Artifact(url))
              logger.downloadedArtifact(url, success = true)
            }
          }
        }
        futures.foreach(_.get(1L, TimeUnit.MINUTES))
      }
      finally {
        logger.stop()
        pool.shutdown()
      }

      val lines = new String(baos.toByteArray, StandardCharsets.UTF_8).linesIterator.toVector.sorted
      val expectedLines =
        urls.flatten.flatMap(url => Seq(s"Downloading $url", s"Downloaded $url")).toVector.sorted
      assert(lines.length == expectedLines.length)
      val sameLines = lines == expectedLines
      assert(sameLines)
    }
  }
}
