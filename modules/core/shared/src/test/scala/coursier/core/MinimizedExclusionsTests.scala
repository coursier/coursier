package coursier.core

import coursier.core.MinimizedExclusions._
import utest._

object MinimizedExclusionsTests extends TestSuite {

  val tests = Tests {

    // I tried writing property-based tests here, but simple generators weren't catching
    // anything, and complex ones end up being targeted at one specific invalid shape, which we might
    // as well just do manual tests about

    test("manual checks") {
      test {
        val a = ExcludeAll
        val b = ExcludeSpecific(Set(Organization("foo"), Organization("thing")), Set(), Set())
        assert(b.subsetOf(a))
        assert(b.size() <= a.size())
      }
      test {
        val a = ExcludeSpecific(Set(Organization("foo")), Set(), Set())
        val b = ExcludeSpecific(
          Set(),
          Set(),
          Set(Organization("foo") -> ModuleName("a"), Organization("foo") -> ModuleName("b"))
        )
        assert(b.subsetOf(a))
        assert(b.size() <= a.size())
      }
    }

    test("join fast paths and minimization") {
      test("specific-only subset and identity") {
        val a = MinimizedExclusions(Set(
          Organization("org.a") -> ModuleName("m1"),
          Organization("org.a") -> ModuleName("m2")
        ))
        val b = MinimizedExclusions(Set(
          Organization("org.a") -> ModuleName("m1")
        ))
        val c = MinimizedExclusions(Set(
          Organization("org.b") -> ModuleName("m3")
        ))

        assert(a.join(a) eq a)
        assert(a.join(b) eq a)
        assert(b.join(a) eq a)

        val ac = a.join(c)
        assert(ac.toSet() == (a.toSet() ++ c.toSet()))
        assert(!ac(Organization("org.a"), ModuleName("m1")))
        assert(!ac(Organization("org.b"), ModuleName("m3")))
        assert(ac(Organization("org.c"), ModuleName("m4")))
      }

      test("wildcard org/module subsumes specific") {
        val byOrg = MinimizedExclusions(Set(
          Organization("org.a") -> Exclusions.allNames
        ))
        val byMod = MinimizedExclusions(Set(
          Exclusions.allOrganizations -> ModuleName("m2")
        ))
        val spec = MinimizedExclusions(Set(
          Organization("org.a") -> ModuleName("m1"),
          Organization("org.b") -> ModuleName("m2")
        ))
        val spec2 = MinimizedExclusions(Set(
          Organization("org.a") -> ModuleName("m1"),
          Organization("org.c") -> ModuleName("m3")
        ))

        assert(byOrg.join(byOrg) eq byOrg)
        assert(
          byOrg.join(MinimizedExclusions(Set(Organization("org.a") -> ModuleName("m1")))) eq byOrg
        )
        assert(
          MinimizedExclusions(Set(Organization("org.a") -> ModuleName("m1"))).join(byOrg) eq byOrg
        )

        val combined = byOrg.join(byMod)
        assert(combined.join(spec) eq combined)
        assert(spec.join(combined) eq combined)

        val orgPlusSpec2 = byOrg.join(spec2)
        assert(
          orgPlusSpec2.data == ExcludeSpecific(
            Set(Organization("org.a")),
            Set.empty,
            Set(Organization("org.c") -> ModuleName("m3"))
          )
        )
        assert(orgPlusSpec2.join(byOrg) eq orgPlusSpec2)
        assert(byOrg.join(orgPlusSpec2) eq orgPlusSpec2)
      }
    }
  }

}
