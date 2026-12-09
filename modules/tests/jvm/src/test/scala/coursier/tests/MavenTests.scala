package coursier.tests

import java.io.File

import coursier.core.{Attributes, Classifier, Dependency, Resolution, ResolutionProcess, Type}
import coursier.maven.MavenRepository
import coursier.tests.compatibility.executionContext
import coursier.tests.util.ToFuture
import coursier.util.Task
import coursier.util.StringInterpolators._
import utest._
import coursier.version.VersionConstraint

object MavenTests extends TestSuite {

  // only tested on the JVM for lack of support of XML attributes in the platform-dependent XML stubs

  private val runner = new TestRunner

  val tests = Tests {
    test("testSnapshotNoVersioning") {

      val dep =
        Dependency(mod"com.abc:test-snapshot-special", VersionConstraint("0.1.0-SNAPSHOT"))
          .copy(transitive = false)
          .withAttributes(Attributes.empty)

      val repoBase = new File(HandmadeMetadata.repoBase, "http/abc.com")
        .toURI
        .toASCIIString
        .stripSuffix("/") + "/"
      val repo = MavenRepository(repoBase)

      val mainJarUrl =
        repoBase + "com/abc/test-snapshot-special/0.1.0-SNAPSHOT/test-snapshot-special-0.1.0-20170421.034426-82.jar"
      val sourcesJarUrl =
        repoBase + "com/abc/test-snapshot-special/0.1.0-SNAPSHOT/test-snapshot-special-0.1.0-20170421.034426-82-sources.jar"

      test - runner.withArtifacts(
        dep = dep.withAttributes(Attributes(Type.jar, Classifier.empty)),
        extraRepos = Seq(repo),
        classifierOpt = None
      ) {
        case Seq(artifact) =>
          assert(artifact.url == mainJarUrl)
        case other =>
          throw new Exception(
            s"Unexpected number of artifacts\n${other.mkString(System.lineSeparator())}"
          )
      }

      test - runner.withArtifacts(
        dep = dep.withAttributes(Attributes(Type.source, Classifier.empty)),
        extraRepos = Seq(repo),
        classifierOpt = Some(Classifier.sources)
      ) {
        case Seq(artifact) =>
          assert(artifact.url == sourcesJarUrl)
        case other =>
          throw new Exception(
            s"Unexpected number of artifacts\n${other.mkString(System.lineSeparator())}"
          )
      }
    }

    test("timestamped snapshot version") {

      // Asking directly for build 82, which is there, works

      val dep =
        Dependency(
          mod"com.abc:test-snapshot-special",
          VersionConstraint("0.1.0-20170421.034426-82")
        )
          .copy(transitive = false)
          .withAttributes(Attributes(Type.jar, Classifier.empty))

      val repoBase = new File(HandmadeMetadata.repoBase, "http/abc.com")
        .toURI
        .toASCIIString
        .stripSuffix("/") + "/"
      val repo = MavenRepository(repoBase)

      val mainJarUrl =
        repoBase + "com/abc/test-snapshot-special/0.1.0-SNAPSHOT/test-snapshot-special-0.1.0-20170421.034426-82.jar"

      runner.withArtifacts(
        dep = dep,
        extraRepos = Seq(repo),
        classifierOpt = None
      ) {
        case Seq(artifact) =>
          assert(artifact.url == mainJarUrl)
        case other =>
          throw new Exception(
            s"Unexpected number of artifacts\n${other.mkString(System.lineSeparator())}"
          )
      }
    }

    test("timestamped snapshot version not found") {

      // The snapshot metadata of test-snapshot-special points at build 82. Asking for build 81,
      // which isn't there, should fail, rather than silently give build 82.

      val dep =
        Dependency(
          mod"com.abc:test-snapshot-special",
          VersionConstraint("0.1.0-20170421.034426-81")
        )
          .copy(transitive = false)

      val repoBase = new File(HandmadeMetadata.repoBase, "http/abc.com")
        .toURI
        .toASCIIString
        .stripSuffix("/") + "/"
      val repo = MavenRepository(repoBase)

      val resTask = ResolutionProcess(Resolution().copy(rootDependencies = Seq(dep)))
        .run0(ResolutionProcess.fetch0(Seq(repo), compatibility.taskArtifact))

      ToFuture[Task].toFuture(executionContext, resTask).map { res =>
        val artifacts = res.dependencyArtifacts0().map(_._3.url)
        assert(artifacts.isEmpty)
        assert(res.errors0.map(_._1._1) == Seq(dep.module))
      }
    }
  }
}
