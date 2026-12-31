package coursier.cache.digest

import java.util.UUID

import utest._

object SecureRandomTests extends TestSuite {
  val tests = Tests {
    test("bytes") {
      assert(SecureRandom.bytes(0).isEmpty)
      val a = SecureRandom.bytes(32)
      val b = SecureRandom.bytes(32)
      assert(a.length == 32)
      assert(!a.sameElements(b))
    }
    test("uuid") {
      val uuids = Seq.fill(1000)(SecureRandom.uuid())
      assert(uuids.distinct.length == uuids.length)
      assert(uuids.forall(_.version() == 4))
      assert(uuids.forall(_.variant() == 2))
      assert(uuids.forall(uuid => UUID.fromString(uuid.toString) == uuid))
    }
  }
}
