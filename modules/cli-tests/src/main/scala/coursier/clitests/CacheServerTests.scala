package coursier.clitests

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.{ConcurrentLinkedQueue, Executors}

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import utest._

import scala.jdk.CollectionConverters._

/** Checks that launchers go through the cache server that `COURSIER_CACHE_SERVER` points at
  *
  * Unlike `ServerTests`, these don't need the `server` command, that some launchers don't have.
  */
abstract class CacheServerTests extends TestSuite {

  def launcher: String

  // doesn't exist, only the fake cache server can give files for it
  private val repo = "https://repo.invalid/maven"

  private val files = Map(
    s"$repo/org/foo/foo/maven-metadata.xml" ->
      """<?xml version="1.0" encoding="UTF-8"?>
        |<metadata>
        |  <groupId>org.foo</groupId>
        |  <artifactId>foo</artifactId>
        |  <versioning>
        |    <latest>1.2</latest>
        |    <release>1.2</release>
        |    <versions><version>1.1</version><version>1.2</version></versions>
        |  </versioning>
        |</metadata>
        |""".stripMargin,
    s"$repo/org/foo/foo/1.2/foo-1.2.pom" ->
      """<?xml version="1.0" encoding="UTF-8"?>
        |<project>
        |  <modelVersion>4.0.0</modelVersion>
        |  <groupId>org.foo</groupId>
        |  <artifactId>foo</artifactId>
        |  <version>1.2</version>
        |</project>
        |""".stripMargin
  )

  /** Runs `f` with the environment to use a fake cache server, the directory of its cache, and the
    * URLs it's asked
    */
  private def withCacheServer[T](
    f: (Map[String, String], os.Path, () => Seq[String]) => T
  ): T =
    TestUtil.withTempDir { tmpDir =>
      val cacheDir     = os.Path(tmpDir) / "cache"
      val expectedAuth = "Basic " + Base64.getEncoder.encodeToString("user:pass".getBytes)
      val requested    = new ConcurrentLinkedQueue[String]

      def respond(exchange: HttpExchange, code: Int, content: String): Unit = {
        val bytes = content.getBytes(StandardCharsets.UTF_8)
        exchange.sendResponseHeaders(code, bytes.length)
        exchange.getResponseBody.write(bytes)
      }

      def error(url: String) =
        ujson.Obj(
          "error" -> ujson.Obj(
            "type"    -> "not found",
            "message" -> url,
            "exception" ->
              ujson.Obj("className" -> "", "message" -> "", "stackTrace" -> ujson.Arr())
          )
        )

      val pool   = Executors.newCachedThreadPool()
      val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      server.setExecutor(pool)
      server.createContext(
        "/",
        exchange =>
          try {
            val body = new String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
            if (exchange.getRequestHeaders.getFirst("Authorization") != expectedAuth)
              respond(exchange, 401, "Unauthorized")
            else {
              val url  = ujson.read(body)("artifact")("url").str
              val path = os.SubPath(url.replace("://", "/"))
              val response =
                if (exchange.getRequestURI.getPath == "/path")
                  ujson.Obj("path" -> path.toString)
                else {
                  requested.add(url)
                  files.get(url) match {
                    case Some(content) =>
                      os.write.over(cacheDir / path, content, createFolders = true)
                      ujson.Obj("path" -> path.toString)
                    case None => error(url)
                  }
                }
              respond(exchange, 200, response.render())
            }
          }
          finally exchange.close()
      )
      server.start()
      try {
        val address = server.getAddress
        val env = Map(
          "COURSIER_CACHE"                 -> cacheDir.toString,
          "COURSIER_CACHE_SERVER"          -> s"http://127.0.0.1:${address.getPort}",
          "COURSIER_CACHE_SERVER_USER"     -> "user",
          "COURSIER_CACHE_SERVER_PASSWORD" -> "pass"
        )
        f(env, cacheDir, () => requested.asScala.toVector)
      }
      finally {
        server.stop(0)
        pool.shutdownNow()
      }
    }

  val tests = Tests {
    test("get") {
      withCacheServer { (env, cacheDir, requested) =>
        val url  = s"$repo/org/foo/foo/1.2/foo-1.2.pom"
        val path = os.Path(os.proc(launcher, "get", url).call(env = env).out.trim())
        assert(path == cacheDir / os.SubPath(url.replace("://", "/")))
        assert(os.read(path) == files(url))
        assert(requested() == Seq(url))
      }
    }

    test("resolve") {
      withCacheServer { (env, _, requested) =>
        val output =
          os.proc(launcher, "resolve", "--no-default", "-r", repo, "org.foo:foo:latest.release")
            .call(env = env)
            .out.trim()
        assert(output == "org.foo:foo:1.2:default")
        assert(files.keySet.subsetOf(requested().toSet))
      }
    }

    test("wrong credentials") {
      withCacheServer { (env, _, requested) =>
        val res = os.proc(launcher, "get", s"$repo/org/foo/foo/1.2/foo-1.2.pom")
          .call(
            env = env + ("COURSIER_CACHE_SERVER_PASSWORD" -> "nope"),
            check = false,
            mergeErrIntoOut = true
          )
        assert(res.exitCode != 0)
        assert(res.out.text().contains("HTTP 401"))
        assert(requested().isEmpty)
      }
    }
  }
}
