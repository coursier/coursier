package coursier.tests

import coursier.Versions
import coursier.core.Repository
import coursier.maven.MavenRepository
import coursier.util.{EitherT, Gather}
import coursier.util.StringInterpolators._
import coursier.version.{Latest, Version}
import utest._

import coursier.tests.AssertCompat.assert
import scala.async.Async.{async, await}

object VersionsTests extends TestSuite {

  import TestHelpers.{ec, cache}

  private val versions = Versions()
    .copy(cache = cache)

  val tests = Tests {
    test("simple") {
      async {
        val shapelessVersions =
          await(versions.withModule(mod"com.chuusai:shapeless_2.12").versions().future()).available0
        val expectedShapelessVersions = Seq(
          Version("2.3.2"),
          Version("2.3.3"),
          Version("2.3.4-M1"),
          Version("2.3.4"),
          Version("2.3.5"),
          Version("2.3.6"),
          Version("2.3.7"),
          Version("2.3.8"),
          Version("2.3.9"),
          Version("2.3.10"),
          Version("2.3.11"),
          Version("2.3.12"),
          Version("2.3.13"),
          Version("2.4.0-M1")
        )
        assert(shapelessVersions == expectedShapelessVersions)
      }
    }

    test("mergeHostedVersions") {
      type Id[A] = A
      implicit val idGather: Gather[Id] =
        new Gather[Id] {
          def point[A](a: A): A                 = a
          def bind[A, B](elem: A)(f: A => B): B = f(elem)
          def gather[A](elems: Seq[A]): Seq[A]  = elems
        }
      def listing(latest: String, release: String, versions: String*): String =
        s"""<metadata>
           |  <groupId>org.example</groupId>
           |  <artifactId>lib</artifactId>
           |  <versioning>
           |    <latest>$latest</latest>
           |    <release>$release</release>
           |    <versions>${versions.map(v => s"<version>$v</version>").mkString}</versions>
           |  </versioning>
           |</metadata>
           |""".stripMargin
      val files = Map(
        "https://a.example.com/maven2/org/example/lib/maven-metadata.xml" ->
          listing("3.0-SNAPSHOT", "2.0", "2.0", "3.0-SNAPSHOT"),
        "https://b.example.com/maven2/org/example/lib/maven-metadata.xml" ->
          listing("1.0", "1.0", "1.0")
      )
      val fetch: Repository.Fetch[Id] = artifact =>
        EitherT[Id, String, String](files.get(artifact.url).toRight(s"not found: ${artifact.url}"))
      val repositories = Seq(
        // only hosts releases, so it doesn't list 3.0-SNAPSHOT
        MavenRepository("https://a.example.com/maven2").copy(snapshots = false),
        MavenRepository("https://b.example.com/maven2")
      )
      val results = repositories.map { repo =>
        repo -> repo.versions(mod"org.example:lib", fetch).run.map(_._1)
      }
      val merged = Versions.Result(results).versions
      assert(merged.latest(Latest.Integration) == Some(Version("2.0")))
      assert(merged.latest(Latest.Release) == Some(Version("2.0")))
      assert(merged.available0 == List(Version("1.0"), Version("2.0")))
    }
  }

}
