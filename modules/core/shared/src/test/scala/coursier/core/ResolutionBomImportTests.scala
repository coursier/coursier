package coursier.core

import coursier.util.{Artifact, Monad}
import coursier.version.{Version => Version0, VersionConstraint => VersionConstraint0}
import utest._

object ResolutionBomImportTests extends TestSuite {

  private object DummySource extends ArtifactSource {
    def artifacts(
      dependency: Dependency,
      project: Project,
      overrideClassifiers: Option[Seq[Classifier]]
    ): Seq[(Publication, Artifact)] = Nil
  }

  private type Id[T] = T
  private implicit val idMonad: Monad[Id] = new Monad[Id] {
    def point[A](a: A): A                 = a
    def bind[A, B](elem: A)(f: A => B): B = f(elem)
  }

  private def mod(name: String): Module =
    Module(Organization("org.example"), ModuleName(name), Map.empty)

  private def importEntry(name: String, ver: String): (Variant, Dependency) =
    Variant.Configuration(Configuration.`import`) -> Dependency(
      mod(name),
      VersionConstraint0(ver),
      VariantSelector.emptyConfiguration,
      MinimizedExclusions.zero,
      Publication.empty,
      optional0 = None,
      transitive = true
    )

  private def compileEntry(name: String, ver: String): (Variant, Dependency) =
    Variant.Configuration(Configuration.compile) -> Dependency(
      mod(name),
      VersionConstraint0(ver),
      VariantSelector.emptyConfiguration,
      MinimizedExclusions.zero,
      Publication.empty,
      optional0 = None,
      transitive = true
    )

  private def proj(
    name: String,
    ver: String = "1.0",
    parent: Option[(Module, VersionConstraint0)] = None,
    props: Seq[(String, String)] = Nil,
    deps: Seq[(Variant, Dependency)] = Nil,
    depMgmt: Seq[(Variant, Dependency)] = Nil
  ): ((Module, VersionConstraint0), Project) = {
    val m = mod(name)
    (m, VersionConstraint0(ver)) -> Project(
      module = m,
      version0 = Version0(ver),
      dependencies0 = deps,
      configurations = Map(
        Configuration.compile -> Seq.empty,
        Configuration.runtime -> Seq(Configuration.compile),
        Configuration.default -> Seq(Configuration.runtime)
      ),
      parent0 = parent,
      dependencyManagement0 = depMgmt,
      properties = props,
      profiles = Nil,
      versions = None,
      snapshotVersioning = None,
      packagingOpt = None,
      relocated = false,
      actualVersionOpt0 = None,
      publications0 = Nil,
      info = Info.empty,
      overrides = Overrides.empty,
      variants = Map.empty,
      variantPublications = Map.empty
    )
  }

  private def run(
    root: Dependency,
    projects: Map[(Module, VersionConstraint0), Project]
  ): Resolution = {
    val fetch: ResolutionProcess.Fetch0[Id] = modVers =>
      modVers.map { mv =>
        mv -> projects.get(mv).toRight(Seq(s"Not found: $mv")).map((DummySource, _))
      }
    ResolutionProcess(Resolution().copy(rootDependencies = Seq(root))).run0[Id](fetch)
  }

  val tests = Tests {
    test("child BOM version from parent properties") {
      val parentBom = proj(
        "parent-bom",
        depMgmt = Seq(compileEntry("lib-a", "1.0"))
      )
      val childBom = proj(
        "child-bom",
        depMgmt = Seq(compileEntry("lib-b", "2.0"))
      )
      val parent = proj(
        "parent",
        props = Seq("child.bom.ver" -> "1.0"),
        depMgmt = Seq(importEntry("parent-bom", "1.0"))
      )
      val child = proj(
        "child",
        parent = Some((mod("parent"), VersionConstraint0("1.0"))),
        deps = Seq(compileEntry("lib-a", ""), compileEntry("lib-b", "")),
        depMgmt = Seq(importEntry("child-bom", "${child.bom.ver}"))
      )
      val libA = proj("lib-a", "1.0")
      val libB = proj("lib-b", "2.0")

      val projects = Map(parentBom, childBom, parent, child, libA, libB)
      val root = Dependency(
        mod("child"),
        VersionConstraint0("1.0"),
        VariantSelector.ConfigurationBased(Configuration.defaultRuntime),
        MinimizedExclusions.zero,
        Publication.empty,
        optional0 = None,
        transitive = true
      )

      val res = run(root, projects)
      assert(res.isDone)
      assert(res.errors0.isEmpty)
      assert(res.retainedVersions.get(mod("lib-a")).contains(Version0("1.0")))
      assert(res.retainedVersions.get(mod("lib-b")).contains(Version0("2.0")))
    }

    test("literal BOM import alongside a parent") {
      val literalBom = proj(
        "literal-bom",
        depMgmt = Seq(compileEntry("lib-a", "3.0"))
      )
      val parent = proj("parent")
      val child = proj(
        "child",
        parent = Some((mod("parent"), VersionConstraint0("1.0"))),
        deps = Seq(compileEntry("lib-a", "")),
        depMgmt = Seq(importEntry("literal-bom", "1.0"))
      )
      val libA = proj("lib-a", "3.0")

      val projects = Map(literalBom, parent, child, libA)
      val root = Dependency(
        mod("child"),
        VersionConstraint0("1.0"),
        VariantSelector.ConfigurationBased(Configuration.defaultRuntime),
        MinimizedExclusions.zero,
        Publication.empty,
        optional0 = None,
        transitive = true
      )

      val res = run(root, projects)
      assert(res.isDone)
      assert(res.errors0.isEmpty)
      assert(res.retainedVersions.get(mod("lib-a")).contains(Version0("3.0")))
    }

    test("handles parent cycle without looping") {
      val a = proj(
        "cyc-a",
        parent = Some((mod("cyc-b"), VersionConstraint0("1.0"))),
        depMgmt = Seq(importEntry("cyc-bom", "${ver}"))
      )
      val b = proj(
        "cyc-b",
        parent = Some((mod("cyc-a"), VersionConstraint0("1.0")))
      )
      val projects = Map(a, b)
      val root = Dependency(
        mod("cyc-a"),
        VersionConstraint0("1.0"),
        VariantSelector.ConfigurationBased(Configuration.defaultRuntime),
        MinimizedExclusions.zero,
        Publication.empty,
        optional0 = None,
        transitive = true
      )

      val res = run(root, projects)
      assert(res.isDone)
      assert(res.errors0.nonEmpty)
    }
  }
}
