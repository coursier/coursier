package coursier.cache

import java.nio.charset.StandardCharsets
import java.util.Base64

import com.github.plokhotnyuk.jsoniter_scala.core._
import utest._

import scala.cli.config.Secret
import scala.concurrent.duration.DurationInt

import coursier.cache.TestUtil._
import coursier.cache.server.Model
import coursier.util.{Artifact, Task}

/** Tests of the requests [[RemoteCache]] sends, and of how it handles their responses
  *
  * These run on both the JVM and Scala Native, against a fake cache server. `RemoteCacheTests` runs
  * it against the actual one, on the JVM only.
  */
object RemoteCacheClientTests extends TestSuite {

  // doesn't exist, only the fake server can give something for it
  private val url          = "https://repo.invalid/maven/héllo.txt"
  private val relativePath = "https/repo.invalid/maven/héllo.txt"
  private val content      = "from the cache server"

  private def json[T: JsonValueCodec](value: T): RawHttpServer.Response =
    RawHttpServer.ok(writeToString(value), Seq("Content-Type" -> "application/json"))

  /** A server that "downloads" `url` upon `/get` requests, like an actual one would */
  private def withFakeServer[T](
    getResponse: os.Path => RawHttpServer.Response = { cacheDir =>
      os.write.over(cacheDir / os.SubPath(relativePath), content, createFolders = true)
      json(Model.GetResponse(Some(relativePath), None))
    }
  )(f: (RequestLog, String, RemoteCache[Task]) => T): T =
    withTmpDir { dir =>
      val cacheDir = dir / "cache"
      val log      = new RequestLog
      RawHttpServer.withServer(log) { entry =>
        entry.path match {
          case "/path" => json(Model.PathResponse(Some(relativePath), None))
          case "/get"  => getResponse(cacheDir)
          case _       => RawHttpServer.notFound
        }
      } { baseUrl =>
        f(log, baseUrl, RemoteCache[Task](baseUrl, cacheDir.toIO))
      }
    }

  private def get(cache: RemoteCache[Task]): Either[ArtifactError, os.Path] =
    cache.file(Artifact(url)).run
      .unsafeRun(wrapExceptions = true)(cache.ec)
      .map(os.Path(_))

  private def basicAuth(credentials: String): Some[String] =
    Some(
      "Basic " +
        Base64.getEncoder.encodeToString(credentials.getBytes(StandardCharsets.UTF_8))
    )

  val tests = Tests {

    test("files are asked to the server") {
      withFakeServer() { (log, _, cache) =>
        val file = get(cache.copy(
          basicAuth = Some(Secret("user:pass")),
          cachePolicies = Seq(CachePolicy.LocalOnly, CachePolicy.FetchMissing),
          ttl = Some(2.hours)
        )).fold(e => throw e, identity)

        assert(file == os.Path(cache.location) / os.SubPath(relativePath))
        assert(os.read(file) == content)

        assert(log.methodsAndPaths == Seq("POST" -> "/path", "POST" -> "/get"))
        assert(log.entries.forall(_.header("Authorization") == basicAuth("user:pass")))
        assert(log.entries.forall(_.header("Content-Type").contains("application/json")))

        val Seq(pathEntry, getEntry) = log.entries
        assert(readFromString[Model.PathRequest](pathEntry.body).artifact.url == url)
        val request = readFromString[Model.GetRequest](getEntry.body)
        assert(request.artifact.url == url)
        assert(request.cachePolicies == Seq("LocalOnly", "FetchMissing"))
        assert(request.ttl.map(Model.parseTtl) == Some(Right(Some(2.hours))))
      }
    }

    test("fetch") {
      withFakeServer() { (_, _, cache) =>
        val res = cache.fetch(Artifact(url)).run.unsafeRun(wrapExceptions = true)(cache.ec)
        assert(res == Right(content))
      }
    }

    test("credentials in the server address") {
      withFakeServer() { (log, baseUrl, cache) =>
        val serverUrl = baseUrl.replace("http://", "http://user:pass@")
        assert(get(cache.copy(serverUrl = serverUrl)).isRight)
        assert(log.entries.length == 2)
        assert(log.entries.forall(_.header("Authorization") == basicAuth("user:pass")))
      }
    }

    test("slow server") {
      // the server only responds once it's done downloading things
      val getResponse = (_: os.Path) => {
        Thread.sleep(1500L)
        json(Model.GetResponse(Some(relativePath), None))
      }
      withFakeServer(getResponse) { (_, _, cache) =>
        assert(get(cache).isRight)
      }
    }

    test("not found error") {
      val error = Model.SerializedArtifactError(
        "not found",
        url,
        Model.SerializedException.fromThrowable(new Exception("nope"))
      )
      withFakeServer(_ => json(Model.GetResponse(None, Some(error)))) { (_, _, cache) =>
        val isNotFound = get(cache) match {
          case Left(_: ArtifactError.NotFound) => true
          case _                               => false
        }
        assert(isNotFound)
      }
    }

    test("HTTP error") {
      val response = RawHttpServer.Response(
        "HTTP/1.1 403 Forbidden",
        Seq("Content-Length" -> "13"),
        "Forbidden URL".getBytes(StandardCharsets.UTF_8)
      )
      withFakeServer(_ => response) { (_, _, cache) =>
        val res = get(cache)
        assert(res.left.exists(_.describe.contains("Server returned HTTP 403: Forbidden URL")))
      }
    }

    test("default server credentials") {
      import coursier.util.EnvValues
      def auth(user: Option[String], password: Option[String]) =
        CacheEnv.defaultServerBasicAuth(EnvValues(user, None), EnvValues(None, password))
          .map(_.value)
      assert(auth(None, None) == None)
      assert(auth(Some("user"), Some("pass")) == Some("user:pass"))
    }
  }
}
