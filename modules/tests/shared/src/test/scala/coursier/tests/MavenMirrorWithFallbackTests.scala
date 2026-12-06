package coursier.tests

import coursier.core.Authentication
import coursier.maven.MavenRepository
import coursier.params.{MavenMirror, MavenMirrorWithFallback, Mirror}
import utest._

object MavenMirrorWithFallbackTests extends TestSuite {

  private val central = MavenRepository("https://repo1.maven.org/maven2")
  private val gcs = MavenRepository("https://maven-central.storage-download.googleapis.com/maven2")
  private val other = MavenRepository("https://repo.example.com/maven2")

  private val mirror = MavenMirrorWithFallback(Seq(central.root), gcs.root + "/")

  private def mirrored(root: String): MavenRepository =
    central.copy(root = root, authentication = None, versionsCheckHasModule = false)

  private val mirroredCentral = mirrored(gcs.root)

  val tests = Tests {
    test("keepsTheRepositoryAfterTheMirror") {
      val repositories = Mirror.replace(Seq(other, central), Seq(mirror))
      assert(repositories == Seq(other, mirroredCentral, central))
    }

    test("matchesReturnsTheMirrorOnly") {
      assert(mirror.matches(central) == Some(mirroredCentral))
      assert(mirror.matches(other).isEmpty)
      assert(mirror.replacements(other).isEmpty)
    }

    test("noMatchingRepository") {
      assert(Mirror.replace(Seq(other), Seq(mirror)) == Seq(other))
    }

    test("earlierMirrorTakesPrecedence") {
      val nexus        = MavenMirror(Seq(central.root), "https://nexus.example.com/maven2")
      val repositories = Mirror.replace(Seq(central), Seq(nexus, mirror))
      assert(repositories == Seq(mirrored("https://nexus.example.com/maven2")))
    }

    test("appliesWhenEarlierMirrorsDontMatch") {
      val nexus        = MavenMirror(Seq(other.root), "https://nexus.example.com/maven2")
      val repositories = Mirror.replace(Seq(central), Seq(nexus, mirror))
      assert(repositories == Seq(mirroredCentral, central))
    }

    test("mirrorAlreadyListed") {
      test("before") {
        assert(Mirror.replace(Seq(gcs, central), Seq(mirror)) == Seq(gcs, central))
      }
      test("after") {
        assert(Mirror.replace(Seq(central, gcs), Seq(mirror)) == Seq(central, gcs))
      }
    }

    test("mirrorListedButRedirected") {
      val nexus        = MavenMirror(Seq(gcs.root), "https://nexus.example.com/maven2")
      val repositories = Mirror.replace(Seq(gcs, central), Seq(nexus, mirror))
      val redirected =
        gcs.copy(
          root = "https://nexus.example.com/maven2",
          authentication = None,
          versionsCheckHasModule = false
        )
      assert(repositories == Seq(redirected, mirroredCentral, central))
    }

    test("authentication") {
      val authentication = Authentication("user", "secret")
      val withAuth =
        MavenMirrorWithFallback(Seq(central.root), gcs.root, Some(authentication))
      val expected = mirroredCentral.copy(authentication = Some(authentication))
      assert(withAuth.matches(central) == Some(expected))
      assert(Mirror.replace(Seq(central), Seq(withAuth)) == Seq(expected, central))
    }

    test("mirrorListedWithoutItsCredentials") {
      val authentication = Authentication("user", "secret")
      val withAuth =
        MavenMirrorWithFallback(Seq(central.root), gcs.root, Some(authentication))
      val expected = mirroredCentral.copy(authentication = Some(authentication))
      assert(Mirror.replace(Seq(gcs, central), Seq(withAuth)) == Seq(gcs, expected, central))
    }

    test("mirrorListedWithCredentials") {
      val listed = gcs.copy(authentication = Some(Authentication("user", "secret")))
      assert(Mirror.replace(Seq(listed, central), Seq(mirror)) == Seq(listed, central))
      val sameAuth = MavenMirrorWithFallback(Seq(central.root), gcs.root, listed.authentication)
      assert(Mirror.replace(Seq(listed, central), Seq(sameAuth)) == Seq(listed, central))
    }

    test("mirrorOfItself") {
      val self = MavenMirrorWithFallback(Seq(central.root), central.root)
      assert(Mirror.replace(Seq(central), Seq(self)) == Seq(central))
    }
  }
}
