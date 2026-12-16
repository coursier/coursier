package coursier.install

import utest._

object RawSourceTests extends TestSuite {

  val tests = Tests {

    test("noPrefixes") {
      val source =
        RawSource(List("https://repo.example.com/maven2", "central"), "io.foo:apps", "foo")
      val json = source.repr
      assert(
        json ==
          """{"repositories":["https://repo.example.com/maven2","central"],"channel":"io.foo:apps","id":"foo"}"""
      )
      assert(RawSource.parse(json) == Right(source))
    }

    test("prefixes") {
      val source = RawSource(
        List(
          "releases-only:https://repo.example.com/releases",
          "https://repo.example.com/maven2",
          "snapshots-only:sonatype:snapshots"
        ),
        "io.foo:apps",
        "foo"
      )
      val json = source.repr
      assert(
        json ==
          """{"repositories":["https://repo.example.com/releases","https://repo.example.com/maven2","sonatype:snapshots"],"channel":"io.foo:apps","id":"foo","repositoryPrefixes":["releases-only:","","snapshots-only:"]}"""
      )
      assert(RawSource.parse(json) == Right(source))
    }

    test("unexpectedPrefix") {
      val json =
        """{"repositories":["https://repo.example.com/[organisation]/[module]/[revision]/[artifact].[ext]"],"channel":"io.foo:apps","id":"foo","repositoryPrefixes":["ivy:"]}"""
      assert(RawSource.parse(json).isLeft)
    }

    test("prefixCountMismatch") {
      val json =
        """{"repositories":["https://repo.example.com/maven2"],"channel":"io.foo:apps","id":"foo","repositoryPrefixes":[]}"""
      assert(RawSource.parse(json).isLeft)
    }
  }

}
