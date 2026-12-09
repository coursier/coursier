package coursier.cache

import coursier.cache.TestUtil._
import coursier.credentials.DirectCredentials
import coursier.util.{Artifact, Task}
import utest._

import java.nio.charset.StandardCharsets.UTF_8

/** Where files downloaded with credentials land in the cache, depending on `transparent` */
object FileCacheTransparentCredentialsTests extends TestSuite {

  private val content = "the artifact".getBytes(UTF_8)

  private def credentials(transparent: Boolean) =
    DirectCredentials("localhost", "alice", "s3cret").copy(
      httpsOnly = false,
      transparent = transparent
    )

  private def download(cache: FileCache[Task], url: String): os.Path =
    cache.file(Artifact(url)).run.unsafeRun(wrapExceptions = true)(cache.ec) match {
      case Right(f)  => os.Path(f)
      case Left(err) => sys.error(s"Expected a successful download, got $err")
    }

  private def withServer[T](f: (String, RequestLog) => T): T = {
    val log = new RequestLog
    // credentials from the environment wait for a challenge, see FileCacheAuthRealmTests
    val handler: RequestLog.Entry => RawHttpServer.Response = entry =>
      if (entry.header("Authorization").nonEmpty) RawHttpServer.ok(content)
      else
        RawHttpServer.Response(
          "HTTP/1.1 401 Unauthorized",
          Seq("WWW-Authenticate" -> "Basic realm=\"test\"", "Content-Length" -> "0")
        )
    RawHttpServer.withServer(log)(handler) { baseUrl =>
      f(s"$baseUrl/dir/foo.jar", log)
    }
  }

  private def testCache(dir: os.Path): FileCache[Task] =
    FileCache[Task]((dir / "cache").toIO).copy(
      checksums = Seq(None),
      cachePolicies = Seq(CachePolicy.FetchMissing),
      credentials = Nil
    )

  val tests = Tests {

    test("user in path by default") {
      withServer { (url, log) =>
        withTmpDir { dir =>
          val cache = testCache(dir).addCredentials(credentials(transparent = false))
          val file  = download(cache, url)
          assert(log.entries.last.header("Authorization").nonEmpty)
          assert(file.toIO == cache.localFile(url, Some("alice")))
          assert(file.toIO != cache.localFile(url))
        }
      }
    }

    test("same path as without credentials") {
      withServer { (url, log) =>
        withTmpDir { dir =>
          val withCreds = testCache(dir).addCredentials(credentials(transparent = true))
          val file      = download(withCreds, url)
          // still sent
          assert(log.entries.last.header("Authorization").nonEmpty)
          // no user in the path
          assert(file.toIO == testCache(dir).localFile(url))
          assert(os.read.bytes(file).sameElements(content))

          // found from the cache without credentials, no new request
          val before   = log.entries.length
          val noCreds  = testCache(dir).copy(cachePolicies = Seq(CachePolicy.LocalOnly))
          val fromNone = download(noCreds, url)
          assert(fromNone == file)
          assert(log.entries.length == before)
        }
      }
    }
  }
}
