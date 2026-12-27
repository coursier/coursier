package coursier.tests

import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

import coursier.cache.{ArtifactError, Cache, MockCache}
import coursier.cache.digest.messageDigest
import coursier.paths.Util
import coursier.testcache.TestCache
import coursier.util.{Artifact, EitherT, Task}

import scala.concurrent.{ExecutionContext, Future}

/** The part of [[PlatformTestHelpers]] shared between the JVM and Scala Native */
abstract class JvmNativeTestHelpers {

  lazy val testDataDir =
    Option(System.getenv("COURSIER_TEST_DATA_DIR")).getOrElse {
      sys.error("COURSIER_TEST_DATA_DIR env var not set")
    }

  lazy val handmadeMetadataLocation = {
    val dirStr = Option(System.getenv("COURSIER_TESTS_HANDMADE_METADATA_DIR")).getOrElse {
      sys.error("COURSIER_TESTS_HANDMADE_METADATA_DIR not set")
    }
    val dir = Paths.get(dirStr)
    assert(Files.isDirectory(dir))
    dir
  }

  lazy val handmadeMetadataBase = handmadeMetadataLocation
    .toAbsolutePath
    .toFile // .toFile.toURI gives file:/ URIs, whereas .toUri gives file:/// (the former appears in some test fixtures now)
    .toURI
    .toASCIIString
    .stripSuffix("/") + "/"

  private lazy val cache0 = TestCache.cache[Task]
    .copy(dummyArtifact = { a =>
      a.url.endsWith(".jar") || a.url.endsWith(".klib") || a.url.endsWith(".aar")
    })

  def cache: Cache[Task] = cache0

  lazy val handmadeMetadataCache: Cache[Task] =
    MockCache.create[Task](
      handmadeMetadataLocation,
      baseChangingOpt = Some(handmadeMetadataLocation),
      pool = cache0.pool
    )

  lazy val cacheWithHandmadeMetadata: Cache[Task] =
    cache0
      .copy(extraData = Seq(handmadeMetadataLocation))

  def textResource(path: String)(implicit ec: ExecutionContext): Future[String] =
    Future {
      val p = Paths.get(path)
      val b = Files.readAllBytes(p)
      new String(b, StandardCharsets.UTF_8)
    }

  def maybeWriteTextResource(path: String, content: String): Unit = {
    val p = Paths.get(path)
    System.err.println(s"Writing $p")
    Util.createDirectories(p.getParent)
    Files.write(p, content.getBytes(StandardCharsets.UTF_8))
  }

  def sha1(s: String): String = {
    val md = messageDigest("SHA-1")
    val b  = md.digest(s.getBytes(StandardCharsets.UTF_8))
    new BigInteger(1, b).toString(16)
  }

  def filteringCache(exclude: String, defaultCache: Cache[Task]): Cache[Task] =
    new Cache[Task] {
      override def ec: ExecutionContext = defaultCache.ec
      override def fetch: Cache.Fetch[Task] =
        artifact =>
          if (artifact.url.contains(exclude))
            EitherT.fromEither(Left(s"*$exclude* forbidden here"))
          else defaultCache.fetch(artifact)
      override def file(artifact: Artifact): EitherT[Task, ArtifactError, File] =
        if (artifact.url.contains(exclude))
          EitherT.fromEither(Left(new ArtifactError.DownloadError(
            s"*$exclude* forbidden here",
            None
          )))
        else
          defaultCache.file(artifact)
    }
}
