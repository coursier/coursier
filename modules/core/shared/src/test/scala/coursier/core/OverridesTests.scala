package coursier.core

import coursier.version.{VersionConstraint => VersionConstraint0}
import utest._

object OverridesTests extends TestSuite {

  private def key(
    org: String,
    name: String,
    tpe: Type = Type.jar,
    classifier: Classifier = Classifier.empty
  ): DependencyManagement.Key =
    DependencyManagement.Key(Organization(org), ModuleName(name), tpe, classifier)

  private def values(
    version: String,
    config: Configuration = Configuration.empty,
    exclusions: MinimizedExclusions = MinimizedExclusions.zero,
    optional0: Option[Boolean] = None,
    global: Boolean = false
  ): DependencyManagement.Values =
    DependencyManagement.Values(
      config,
      VersionConstraint0(version),
      exclusions,
      optional0,
      global
    )

  private def applyProps(
    overrides: Overrides,
    props: Map[String, String]
  ): Overrides = {
    val deps = Seq(
      Variant.Configuration(Configuration.compile) -> Dependency(
        Module(Organization("org.example"), ModuleName("lib"), Map.empty),
        VersionConstraint0.empty,
        VariantSelector.emptyConfiguration,
        MinimizedExclusions.zero,
        Publication.empty,
        optional0 = None,
        transitive = true
      )
    )
    val res = Resolution.depsWithDependencyManagement0(
      deps,
      props,
      rawOverridesOpt = Some(overrides),
      rawDependencyManagement = Overrides.empty,
      forceDepMgmtVersions = false,
      keepVariant = _ => true
    )
    res.head._2.overridesMap
  }

  val tests = Tests {

    test("equals ignores mayContainGlobal") {
      val m  = Map(key("org.example", "a") -> values("1.0"))
      val o1 = Overrides(m)
      val o2 = Overrides.make(m, mayContainGlobal = false)
      assert(o1 == o2)
      assert(o1.hashCode == o2.hashCode)
    }

    test("value property substitution") {
      val k1 = key("org.example", "a")
      val k2 = key("org.example", "b")
      val ov = Overrides(
        Map(
          k1 -> values("1.0"),
          k2 -> values("${b.ver}")
        )
      )

      test("unresolved property returns same instance") {
        val out = applyProps(ov, Map("other" -> "2.0"))
        assert(out eq ov)
      }

      test("resolved property updates only matching entry") {
        val deps = Seq(
          Variant.Configuration(Configuration.compile) -> Dependency(
            Module(Organization("org.example"), ModuleName("b"), Map.empty),
            VersionConstraint0.empty,
            VariantSelector.emptyConfiguration,
            MinimizedExclusions.zero,
            Publication.empty,
            optional0 = None,
            transitive = true
          )
        )
        val res = Resolution.depsWithDependencyManagement0(
          deps,
          Map("b.ver" -> "2.0"),
          rawOverridesOpt = None,
          rawDependencyManagement = ov,
          forceDepMgmtVersions = false,
          keepVariant = _ => true
        )
        assert(res.head._2.versionConstraint == VersionConstraint0("2.0"))
      }

      test("resolved to empty removes entry") {
        val deps = Seq(
          Variant.Configuration(Configuration.compile) -> Dependency(
            Module(Organization("org.example"), ModuleName("b"), Map.empty),
            VersionConstraint0("3.0"),
            VariantSelector.emptyConfiguration,
            MinimizedExclusions.zero,
            Publication.empty,
            optional0 = None,
            transitive = true
          )
        )
        val res = Resolution.depsWithDependencyManagement0(
          deps,
          Map("b.ver" -> ""),
          rawOverridesOpt = None,
          rawDependencyManagement = ov,
          forceDepMgmtVersions = true,
          keepVariant = _ => true
        )
        assert(res.head._2.versionConstraint == VersionConstraint0("3.0"))
      }
    }

    test("key property substitution and collisions") {
      val exclA = MinimizedExclusions(Set((Organization("ex"), ModuleName("a"))))
      val exclB = MinimizedExclusions(Set((Organization("ex"), ModuleName("b"))))

      test("non-property key takes precedence over colliding property key") {
        val fixedKey = key("org.example", "target")
        val propKey  = key("org.example", "${name}")
        val ov = Overrides(
          Map(
            fixedKey -> values("1.0", exclusions = exclA),
            propKey  -> values("2.0", exclusions = exclB)
          )
        )
        val deps = Seq(
          Variant.Configuration(Configuration.compile) -> Dependency(
            Module(Organization("org.example"), ModuleName("target"), Map.empty),
            VersionConstraint0.empty,
            VariantSelector.emptyConfiguration,
            MinimizedExclusions.zero,
            Publication.empty,
            optional0 = None,
            transitive = true
          )
        )
        val res = Resolution.depsWithDependencyManagement0(
          deps,
          Map("name" -> "target"),
          rawOverridesOpt = None,
          rawDependencyManagement = ov,
          forceDepMgmtVersions = false,
          keepVariant = _ => true
        )
        assert(res.head._2.versionConstraint == VersionConstraint0("1.0"))
        assert(res.head._2.minimizedExclusions == exclA.join(exclB))
      }

      test("two colliding property keys resolve in key.repr order") {
        val propKeyA = key("org.example", "${a}")
        val propKeyB = key("org.example", "${b}")
        val ov = Overrides(
          Map(
            propKeyB -> values("2.0", exclusions = exclB),
            propKeyA -> values("1.0", exclusions = exclA)
          )
        )
        val deps = Seq(
          Variant.Configuration(Configuration.compile) -> Dependency(
            Module(Organization("org.example"), ModuleName("target"), Map.empty),
            VersionConstraint0.empty,
            VariantSelector.emptyConfiguration,
            MinimizedExclusions.zero,
            Publication.empty,
            optional0 = None,
            transitive = true
          )
        )
        val res = Resolution.depsWithDependencyManagement0(
          deps,
          Map("a" -> "target", "b" -> "target"),
          rawOverridesOpt = None,
          rawDependencyManagement = ov,
          forceDepMgmtVersions = false,
          keepVariant = _ => true
        )
        // "${a}" < "${b}" in repr order, so propKeyA wins version and composes exclusions
        assert(res.head._2.versionConstraint == VersionConstraint0("1.0"))
        assert(res.head._2.minimizedExclusions == exclA.join(exclB))
      }

      test("unresolved key property does not break when another key collides with it") {
        val propKeyA = key("org.example", "${a}")
        val propKeyB = key("org.example", "${b}")
        val ov = Overrides(
          Map(
            propKeyA -> values("1.0", exclusions = exclA),
            propKeyB -> values("2.0", exclusions = exclB)
          )
        )
        val deps = Seq(
          Variant.Configuration(Configuration.compile) -> Dependency(
            Module(Organization("org.example"), ModuleName("${b}"), Map.empty),
            VersionConstraint0.empty,
            VariantSelector.emptyConfiguration,
            MinimizedExclusions.zero,
            Publication.empty,
            optional0 = None,
            transitive = true
          )
        )
        val res = Resolution.depsWithDependencyManagement0(
          deps,
          Map("a" -> "${b}"),
          rawOverridesOpt = None,
          rawDependencyManagement = ov,
          forceDepMgmtVersions = false,
          keepVariant = _ => true
        )
        assert(res.head._2.versionConstraint == VersionConstraint0("1.0"))
        assert(res.head._2.minimizedExclusions == exclA.join(exclB))
      }
    }

    test("Values map functions work with arbitrary functions") {
      val v = values("1.0", config = Configuration("compile"))
      assert(v.mapVersion(_.replace("1", "2")).versionConstraint == VersionConstraint0("2.0"))
      assert(v.mapButVersion(_.toUpperCase).config == Configuration("COMPILE"))
    }

    test("Overrides.add precedence across size combinations") {
      val exclA = MinimizedExclusions(Set((Organization("ex"), ModuleName("a"))))
      val exclB = MinimizedExclusions(Set((Organization("ex"), ModuleName("b"))))

      val bigMap = (1 to 100).map { i =>
        key("org.big", s"mod-$i") -> values(s"1.$i")
      }.toMap + (key("org.shared", "common") -> values("1.0", exclusions = exclB))
      val big = Overrides(bigMap)

      val small = Overrides(
        Map(
          key("org.shared", "common") -> values("2.0", exclusions = exclA),
          key("org.small", "only")    -> values("3.0")
        )
      )

      test("same instance returns itself") {
        assert(Overrides.add(big, big) eq big)
      }

      test("big + small preserves big precedence and composes exclusions") {
        val merged = Overrides.add(big, small)
        assert(merged.get(key("org.shared", "common")).map(_.versionConstraint) ==
          Some(VersionConstraint0("1.0")))
        assert(merged.get(key("org.shared", "common")).map(_.minimizedExclusions) ==
          Some(exclA.join(exclB)))
        assert(merged.get(key("org.small", "only")).map(_.versionConstraint) ==
          Some(VersionConstraint0("3.0")))
        assert(merged.map.size == big.map.size + 1)
      }

      test("small + big preserves small precedence and composes exclusions") {
        val merged = Overrides.add(small, big)
        assert(merged.get(key("org.shared", "common")).map(_.versionConstraint) ==
          Some(VersionConstraint0("2.0")))
        assert(merged.get(key("org.shared", "common")).map(_.minimizedExclusions) ==
          Some(exclA.join(exclB)))
        assert(merged.get(key("org.small", "only")).map(_.versionConstraint) ==
          Some(VersionConstraint0("3.0")))
        assert(merged.map.size == big.map.size + 1)
      }

      test("big + subset of big returns big instance") {
        val subset = Overrides(Map(key("org.big", "mod-1") -> values("9.9")))
        assert(Overrides.add(big, subset) eq big)
      }

      test("varargs with small prefix and big last preserves left-to-right precedence") {
        val s1 = Overrides(Map(key("org.shared", "common") -> values("3.0")))
        val s2 = Overrides(Map(key("org.shared", "common") -> values("2.0", exclusions = exclA)))
        val merged = Overrides.add(s1, s2, big)
        assert(merged.get(key("org.shared", "common")).map(_.versionConstraint) ==
          Some(VersionConstraint0("3.0")))
        assert(merged.get(key("org.shared", "common")).map(_.minimizedExclusions) ==
          Some(exclA.join(exclB)))
      }
    }

    test("filterByKeepVariant") {
      val ov = Overrides(
        Map(
          key("org.example", "a") -> values("1.0", config = Configuration.empty),
          key("org.example", "b") -> values("1.0", config = Configuration.compile),
          key("org.example", "c") -> values("1.0", config = Configuration.test)
        )
      )
      val all = ov.filterByKeepVariant(_ => true)
      assert(all eq ov)

      val noTest = ov.filterByKeepVariant {
        case c: Variant.Configuration => c.configuration != Configuration.test
        case _                        => false
      }
      assert(noTest.contains(key("org.example", "a")))
      assert(noTest.contains(key("org.example", "b")))
      assert(!noTest.contains(key("org.example", "c")))
      assert(noTest.entriesHash == Overrides.computeEntriesHash(noTest.flatten))
    }

    test("incremental entriesHash matches full hash across operations") {
      def checkHash(ov: Overrides): Unit = {
        val recomputed = Overrides.computeEntriesHash(ov.flatten)
        assert(ov.entriesHash == recomputed)
        val fresh = Overrides(ov.flatten)
        assert(ov == fresh)
        assert(ov.hashCode == fresh.hashCode)
      }

      val bigMap = (1 to 40).map { i =>
        key("org.big", s"mod-$i") -> values(s"1.$i")
      }.toMap +
        (key("org.prop", "val-only")  -> values("${v}")) +
        (key("org.prop", "${dynKey}") -> values("2.0")) +
        (key("org.prop", "empty-val") -> values("${empty}"))
      val big = Overrides(bigMap)
      val small =
        Overrides(Map(key("org.big", "mod-1") -> values("9.9"), key("org.s", "x") -> values("1.0")))

      checkHash(big)
      checkHash(Overrides.add(big, small))
      checkHash(Overrides.add(small, big))
      checkHash(big.transform((_, v) => v.copy(config = Configuration.empty)))

      val deps = Seq(
        Variant.Configuration(Configuration.compile) -> Dependency(
          Module(Organization("org.big"), ModuleName("mod-1"), Map.empty),
          VersionConstraint0.empty,
          VariantSelector.emptyConfiguration,
          MinimizedExclusions.zero,
          Publication.empty,
          optional0 = None,
          transitive = true
        )
      )
      val substituted = Resolution.depsWithDependencyManagement0(
        deps,
        Map("v" -> "5.0", "dynKey" -> "mod-2", "empty" -> ""),
        rawOverridesOpt = Some(Overrides.empty),
        rawDependencyManagement = big,
        forceDepMgmtVersions = false,
        keepVariant = _ => true
      )
      checkHash(substituted.head._2.overridesMap)
      assert(!substituted.head._2.overridesMap.contains(key("org.prop", "empty-val")))
      assert(
        substituted.head._2.overridesMap.get(key(
          "org.prop",
          "val-only"
        )).map(_.versionConstraint) ==
          Some(VersionConstraint0("5.0"))
      )
      assert(
        substituted.head._2.overridesMap.get(key("org.prop", "mod-2")).map(_.versionConstraint) ==
          Some(VersionConstraint0("2.0"))
      )
    }
  }
}
