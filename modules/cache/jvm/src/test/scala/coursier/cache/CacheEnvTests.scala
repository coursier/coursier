package coursier.cache

import scala.cli.config.Secret
import utest._

import coursier.util.EnvValues

object CacheEnvTests extends TestSuite {

  val tests = Tests {
    test("defaultServerAddress") {
      test("env wins over prop") {
        assert(
          CacheEnv.defaultServerAddress(
            EnvValues(Some("http://env.example.com"), Some("http://prop.example.com"))
          ) == Some("http://env.example.com")
        )
      }
      test("falls back to prop when env is absent or blank") {
        assert(
          CacheEnv.defaultServerAddress(
            EnvValues(None, Some("http://prop.example.com"))
          ) == Some("http://prop.example.com")
        )
        assert(
          CacheEnv.defaultServerAddress(
            EnvValues(Some("  "), Some(" http://prop.example.com "))
          ) == Some("http://prop.example.com")
        )
      }
      test("none when both absent or blank") {
        assert(CacheEnv.defaultServerAddress(EnvValues(None, None)).isEmpty)
        assert(CacheEnv.defaultServerAddress(EnvValues(Some(""), Some("  "))).isEmpty)
      }
    }

    test("defaultServerBasicAuth") {
      test("env wins over prop") {
        assert(
          CacheEnv.defaultServerBasicAuth(
            EnvValues(Some("env-user"), Some("prop-user")),
            EnvValues(Some("env-pass"), Some("prop-pass"))
          ) == Some(Secret("env-user:env-pass"))
        )
      }
      test("falls back to prop per field") {
        assert(
          CacheEnv.defaultServerBasicAuth(
            EnvValues(None, Some("prop-user")),
            EnvValues(Some("env-pass"), Some("prop-pass"))
          ) == Some(Secret("prop-user:env-pass"))
        )
      }
      test("none when both absent") {
        assert(
          CacheEnv.defaultServerBasicAuth(
            EnvValues(None, None),
            EnvValues(None, None)
          ).isEmpty
        )
      }
    }
  }
}
