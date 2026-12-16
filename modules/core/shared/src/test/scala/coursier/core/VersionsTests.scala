package coursier.core

import coursier.version.{
  Latest => Latest0,
  Version => Version0,
  VersionInterval => VersionInterval0
}
import utest._

object VersionsTests extends TestSuite {

  val tests = Tests {

    test("latest_release") {
      val timestamped = "1.0-20240101.123456-1"
      test("should ignore timestamped snapshots") {
        val v = Versions(
          Version0(timestamped),
          Version0(""),
          List(Version0("0.9"), Version0("1.0-SNAPSHOT"), Version0(timestamped)),
          None
        )
        assert(v.latest(Latest0.Release) == Some(Version0("0.9")))
        assert(v.latest(Latest0.Integration) == Some(Version0(timestamped)))
      }
      test("should ignore a snapshot as release") {
        for (release <- Seq("1.0-SNAPSHOT", timestamped)) {
          val v = Versions(
            Version0(release),
            Version0(release),
            List(Version0("0.9"), Version0(release)),
            None
          )
          assert(v.latest(Latest0.Release) == Some(Version0("0.9")))
        }
      }
      test("should be empty with only snapshots") {
        val v = Versions(
          Version0("1.0-SNAPSHOT"),
          Version0("1.0-SNAPSHOT"),
          List(Version0("1.0-SNAPSHOT"), Version0(timestamped)),
          None
        )
        assert(v.latest(Latest0.Release) == None)
      }
    }

    test("latest_stable") {
      test("should ignore alpha versions") {
        val v =
          Versions(
            Version0("1.1-a1"),
            Version0("1.1-alpha1"),
            List(
              Version0("1.1-alpha1"),
              Version0("1.0.2"),
              Version0("1.0.1"),
              Version0("1.0.0")
            ),
            None
          )
        val candidates = v.candidates(Latest0.Stable).toSeq
        val expected = Seq(
          Version0("1.0.2"),
          Version0("1.0.1"),
          Version0("1.0.0")
        )
        assert(candidates == expected)
      }

      test("should ignore milestones") {
        val v = Versions(
          Version0("1.1-M1"),
          Version0("1.1-M1"),
          List(
            Version0("1.1-M1"),
            Version0("1.0.2"),
            Version0("1.0.1"),
            Version0("1.0.0")
          ),
          None
        )
        val candidates = v.candidates(Latest0.Stable).toSeq
        val expected = Seq(
          Version0("1.0.2"),
          Version0("1.0.1"),
          Version0("1.0.0")
        )
        assert(candidates == expected)
      }
    }

    test("candidatesInInterval") {
      test("should ignore an empty release") {
        val v = Versions(Version0(""), Version0(""), List(Version0("1.0-RC1")), None)
        val candidates =
          v.candidatesInInterval(VersionInterval0(None, Some(Version0("3.0")), false, false)).toList
        assert(candidates == List(Version0("1.0-RC1")))
      }
    }

  }

}
