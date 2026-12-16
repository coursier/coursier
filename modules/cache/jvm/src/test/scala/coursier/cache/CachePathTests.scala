package coursier.cache

import java.io.File
import java.net.MalformedURLException

import coursier.paths.CachePath
import utest._

object CachePathTests extends TestSuite {

  val tests = Tests {
    val cacheDir  = new File(System.getProperty("java.io.tmpdir"), "cs-cache-path-test")
    val cachePath = cacheDir.toPath.normalize()

    test("localFile safe URL") {
      val f = CachePath.localFile(
        "https://repo1.maven.org/maven2/io/trino/trino-hive/467/trino-hive-467.pom",
        cacheDir,
        null,
        false
      )
      assert(
        f.toPath == cachePath.resolve(
          "https/repo1.maven.org/maven2/io/trino/trino-hive/467/trino-hive-467.pom"
        )
      )
    }

    test("localFile escapes unsafe characters and user") {
      val f = CachePath.localFile(
        "https://example.com:8080/a b/c+d?x=1&y=2#frag",
        cacheDir,
        "alice",
        false
      )
      assert(
        f.toPath == cachePath.resolve(
          "https/alice%40example.com%3A8080/a%20b/c%2Bd%3Fx%3D1%26y%3D2%23frag"
        )
      )
    }

    test("localFile handles trailing slash and multiple leading slashes") {
      val f = CachePath.localFile("https:////example.com/dir/", cacheDir, null, false)
      assert(f.toPath == cachePath.resolve("https/example.com/dir/.directory"))
    }

    test("localFile rejects missing protocol and path traversal") {
      val missingProto =
        try {
          CachePath.localFile("no-protocol", cacheDir, null, false)
          false
        }
        catch {
          case _: MalformedURLException => true
        }
      assert(missingProto)

      val traversal =
        try {
          CachePath.localFile("https://example.com/a/../b", cacheDir, null, false)
          false
        }
        catch {
          case _: IllegalArgumentException => true
        }
      assert(traversal)
    }
  }
}
