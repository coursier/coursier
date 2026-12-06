package coursier.tests

import coursier.{CoursierEnv, Repositories}
import coursier.maven.MavenRepository
import coursier.params.Mirror
import coursier.util.EnvValues
import utest._

object PreferredCentralMirrorTests extends TestSuite {

  private val gcsRoot = "https://maven-central.storage-download.googleapis.com/maven2"

  private def mirrored(repo: MavenRepository, root: String): MavenRepository =
    repo.copy(root = root, authentication = None, versionsCheckHasModule = false)

  private def replaceCentral(values: EnvValues): Seq[coursier.core.Repository] =
    Mirror.replace(Seq(Repositories.central), CoursierEnv.preferredCentralMirrors(values))

  private def error(values: EnvValues): String =
    try {
      CoursierEnv.preferredCentralMirrors(values)
      sys.error("Expected an exception")
    }
    catch {
      case e: Exception if e.getMessage.startsWith("Invalid ") => e.getMessage
    }

  val tests = Tests {
    test("unset") {
      assert(CoursierEnv.preferredCentralMirrors(EnvValues(None, None)).isEmpty)
      assert(CoursierEnv.preferredCentralMirrors(EnvValues(Some(" "), None)).isEmpty)
    }

    test("shorthand") {
      val repositories = replaceCentral(EnvValues(Some("gcs"), None))
      assert(repositories == Seq(mirrored(Repositories.central, gcsRoot), Repositories.central))
    }

    test("url") {
      val repositories = replaceCentral(EnvValues(Some(s" $gcsRoot/ "), None))
      assert(repositories == Seq(mirrored(Repositories.central, gcsRoot), Repositories.central))
    }

    test("javaProperty") {
      val repositories = replaceCentral(EnvValues(None, Some("gcs-eu")))
      val euRoot       = "https://maven-central-eu.storage-download.googleapis.com/maven2"
      assert(repositories == Seq(mirrored(Repositories.central, euRoot), Repositories.central))
    }

    test("envVarTakesPrecedence") {
      val repositories = replaceCentral(EnvValues(Some("gcs"), Some("gcs-eu")))
      assert(repositories == Seq(mirrored(Repositories.central, gcsRoot), Repositories.central))
    }

    test("credentials") {
      val values       = EnvValues(Some("https://user:secret@mirror.example.com/maven2"), None)
      val repositories = replaceCentral(values)
      val mirror = repositories.head match {
        case m: MavenRepository => m
        case other              => sys.error(s"Expected a Maven repository, got $other")
      }
      assert(mirror.root == "https://mirror.example.com/maven2")
      assert(mirror.authentication.flatMap(_.userOpt) == Some("user"))
      assert(mirror.authentication.flatMap(_.passwordOpt) == Some("secret"))
      assert(repositories.tail == Seq(Repositories.central))
    }

    test("otherCentralUrl") {
      val central = MavenRepository("https://repo.maven.apache.org/maven2/")
      val repositories =
        Mirror.replace(
          Seq(central),
          CoursierEnv.preferredCentralMirrors(EnvValues(Some("gcs"), None))
        )
      assert(repositories == Seq(mirrored(central, gcsRoot), central))
    }

    test("otherRepositoriesUntouched") {
      val other = MavenRepository("https://repo.example.com/maven2")
      val repositories =
        Mirror.replace(
          Seq(other),
          CoursierEnv.preferredCentralMirrors(EnvValues(Some("gcs"), None))
        )
      assert(repositories == Seq(other))
    }

    test("notMaven") {
      val message = error(EnvValues(Some("ivy2Local"), None))
      assert(message.contains(CoursierEnv.preferCentralMirror.envName))
      assert(message.contains("not a Maven repository"))
    }

    test("malformed") {
      val message = error(EnvValues(None, Some("foo:bar")))
      assert(message.contains(CoursierEnv.preferCentralMirror.propName))
    }
  }
}
