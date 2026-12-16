package coursier.core

import coursier.core.Validation._
import coursier.version.{VersionConstraint => VersionConstraint0}
import dataclass.{data, since}

import java.util.concurrent.ConcurrentMap

/** Dependencies with the same @module will typically see their @version-s merged.
  *
  * The remaining fields are left untouched, some being transitively propagated (exclusions,
  * optional, in particular).
  */
@data(
  apply = false,
  settersCallApply = true,
  cachedHashCode = true,
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class Dependency(
  module: Module,
  versionConstraint: VersionConstraint0,
  variantSelector: VariantSelector,
  minimizedExclusions: MinimizedExclusions,
  publication: Publication,
  // Maven-specific
  optional0: Option[Boolean],
  transitive: Boolean,
  @since
  @deprecated("Use overridesMap instead", "2.1.23")
  overrides: DependencyManagement.Map =
    Map.empty[DependencyManagement.Key, DependencyManagement.Values],
  @since
  @deprecated("Use bomDependencies instead", "2.1.19")
  boms: Seq[(Module, String)] = Nil,
  @since
  bomDependencies: Seq[BomDependency] = Nil,
  @since
  overridesMap: Overrides =
    Overrides.empty,
  @since
  endorseStrictVersions: Boolean = false
) {
  assertValid(versionConstraint.asString, "version")

  @deprecated("Use optional0 instead", "2.1.25")
  def optional: Boolean =
    optional0.getOrElse(false)

  def withOptional(optional: Boolean): Dependency =
    copy(optional0 = Some(optional))

  @deprecated("Use the override accepting an Option[Boolean] instead", "2.1.25")
  def this(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency],
    overridesMap: Overrides,
    endorseStrictVersions: Boolean
  ) = this(
    module,
    versionConstraint,
    variantSelector,
    minimizedExclusions,
    publication,
    Some(optional),
    transitive,
    overrides,
    boms,
    bomDependencies,
    overridesMap,
    endorseStrictVersions
  )

  private def this(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency],
    overridesMap: Overrides
  ) = this(
    module,
    versionConstraint,
    variantSelector,
    minimizedExclusions,
    publication,
    Some(optional),
    transitive,
    overrides,
    boms,
    bomDependencies,
    overridesMap,
    endorseStrictVersions = false
  )

  private def this(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency]
  ) = this(
    module,
    versionConstraint,
    variantSelector,
    minimizedExclusions,
    publication,
    optional,
    transitive,
    overrides,
    boms,
    bomDependencies,
    Overrides(overrides)
  )

  private def this(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)]
  ) = this(
    module,
    versionConstraint,
    variantSelector,
    minimizedExclusions,
    publication,
    optional,
    transitive,
    overrides,
    boms,
    Nil
  )

  private def this(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map
  ) = this(
    module,
    versionConstraint,
    variantSelector,
    minimizedExclusions,
    publication,
    optional,
    transitive,
    overrides,
    Nil
  )

  private def this(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ) = this(
    module,
    versionConstraint,
    variantSelector,
    minimizedExclusions,
    publication,
    optional,
    transitive,
    Map.empty[DependencyManagement.Key, DependencyManagement.Values]
  )

  private[coursier] lazy val parsedVersionConstraint =
    PropertyExpr.parse(versionConstraint.asString)

  def moduleVersionConstraint: (Module, VersionConstraint0) = (module, versionConstraint)

  @deprecated("Prefer moduleVersionConstraint instead", "2.1.25")
  def moduleVersion: (Module, String) = (module, versionConstraint.asString)

  def asBomDependency: BomDependency = {
    val config = variantSelector match {
      case c: VariantSelector.ConfigurationBased => c.configuration
      case _: VariantSelector.AttributesBased    => Configuration.empty
    }
    BomDependency(module, versionConstraint, config)
  }

  @deprecated(
    "Prefer using versionConstraint instead (versionConstraint.asString to get a printable string)",
    "2.1.25"
  )
  def version: String =
    versionConstraint.asString
  @deprecated("Prefer withVersionConstraint instead", "2.1.25")
  def withVersion(newVersion: String): Dependency =
    if (newVersion == version) this
    else copy(versionConstraint = VersionConstraint0(newVersion))

  @deprecated("Use variantSelector instead", "2.1.25")
  def configuration: Configuration =
    variantSelector match {
      case c: VariantSelector.ConfigurationBased => c.configuration
      case _: VariantSelector.AttributesBased =>
        sys.error("Deprecated method doesn't support Gradle Module variant selectors")
    }
  @deprecated("Use withVariantSelector instead", "2.1.25")
  def withConfiguration(newConfiguration: Configuration): Dependency =
    if (variantSelector.asConfiguration.contains(newConfiguration)) this
    else copy(variantSelector = VariantSelector.ConfigurationBased(newConfiguration))

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def this(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ) =
    this(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def this(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map
  ) =
    this(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def this(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)]
  ) =
    this(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides,
      boms
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def this(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency]
  ) =
    this(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides,
      boms,
      bomDependencies
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def this(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency],
    overridesMap: Overrides
  ) =
    this(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides,
      boms,
      bomDependencies,
      overridesMap
    )

  def this(
    module: Module,
    version: VersionConstraint0,
    configuration: Configuration,
    minimizedExclusions: Set[(Organization, ModuleName)],
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ) = this(
    module,
    version,
    VariantSelector.ConfigurationBased(configuration),
    MinimizedExclusions(minimizedExclusions),
    publication,
    Some(optional),
    transitive
  )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def this(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: Set[(Organization, ModuleName)],
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ) = this(
    module,
    VersionConstraint0(version),
    VariantSelector.ConfigurationBased(configuration),
    MinimizedExclusions(minimizedExclusions),
    publication,
    optional,
    transitive
  )

  private def deprecatedBoms      = DependencyInternals.deprecatedBoms(this)
  private def deprecatedOverrides = DependencyInternals.deprecatedOverrides(this)

  def mavenPrefix: String =
    Dependency.mavenPrefix(module, attributes)

  def attributes: Attributes =
    publication.attributes

  def withAttributes(attributes: Attributes): Dependency =
    copy(
      publication = publication.copy(`type` = attributes.`type`, classifier = attributes.classifier)
    )
  def withPublication(name: String): Dependency =
    copy(publication = Publication(name, Type.empty, Extension.empty, Classifier.empty))
  def withPublication(name: String, `type`: Type): Dependency =
    copy(publication = Publication(name, `type`, Extension.empty, Classifier.empty))
  def withPublication(name: String, `type`: Type, ext: Extension): Dependency =
    copy(publication = Publication(name, `type`, ext, Classifier.empty))
  def withPublication(
    name: String,
    `type`: Type,
    ext: Extension,
    classifier: Classifier
  ): Dependency =
    copy(publication = Publication(name, `type`, ext, classifier))

  @deprecated(
    "This method will be dropped in favor of withMinimizedExclusions in a future version",
    "2.1.0-M6"
  )
  def withExclusions(newExclusions: Set[(Organization, ModuleName)]): Dependency =
    copy(minimizedExclusions = MinimizedExclusions(newExclusions))
  private[core] def withVersionConstraintConserve(versionConstraint: VersionConstraint0)
    : Dependency =
    if (versionConstraint == this.versionConstraint) this
    else copy(versionConstraint = versionConstraint)
  @deprecated(
    "This method will be dropped in favor of minimizedExclusions() in a future version",
    "2.1.0-M6"
  )
  def exclusions(): Set[(Organization, ModuleName)] = minimizedExclusions.toSet()

  def addExclusion(org: Organization, name: ModuleName): Dependency =
    copy(
      minimizedExclusions = minimizedExclusions.join(
        MinimizedExclusions(Set((org, name)))
      )
    )

  def addBom(bomDep: BomDependency): Dependency =
    copy(bomDependencies = bomDependencies :+ bomDep)
  def addBom(module: Module, version: VersionConstraint0): Dependency =
    copy(bomDependencies = bomDependencies :+ BomDependency(module, version, Configuration.empty))
  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def addBom(module: Module, version: String): Dependency =
    copy(
      bomDependencies = bomDependencies :+ BomDependency(
        module,
        VersionConstraint0(version),
        Configuration.empty
      )
    )
  def addBom(module: Module, version: VersionConstraint0, config: Configuration): Dependency =
    copy(bomDependencies = bomDependencies :+ BomDependency(module, version, config))
  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def addBom(module: Module, version: String, config: Configuration): Dependency =
    copy(
      bomDependencies = bomDependencies :+ BomDependency(
        module,
        VersionConstraint0(version),
        config
      )
    )
  def addBoms0(boms: Seq[(Module, VersionConstraint0)]): Dependency =
    copy(
      bomDependencies = this.bomDependencies ++
        boms.map(t => BomDependency(t._1, t._2, Configuration.empty))
    )
  @deprecated("Prefer addBoms0 instead, that accepts a VersionConstraint", "2.1.25")
  def addBoms(boms: Seq[(Module, String)]): Dependency =
    copy(
      bomDependencies = this.bomDependencies ++
        boms.map(t => BomDependency(t._1, VersionConstraint0(t._2), Configuration.empty))
    )
  def addBomDependencies(bomDependencies: Seq[BomDependency]): Dependency =
    copy(bomDependencies = this.bomDependencies ++ bomDependencies)

  def addOverride(key: DependencyManagement.Key, values: DependencyManagement.Values): Dependency =
    copy(
      overridesMap = Overrides.add(overridesMap, Overrides(Map(key -> values)))
    )
  def addOverride(org: Organization, name: ModuleName, version: VersionConstraint0): Dependency = {
    val key = DependencyManagement.Key(org, name, Type.jar, Classifier.empty)
    val values = DependencyManagement.Values(
      Configuration.empty,
      version,
      MinimizedExclusions.zero,
      optional0 = None
    )
    addOverride(key, values)
  }
  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def addOverride(org: Organization, name: ModuleName, version: String): Dependency =
    addOverride(org, name, VersionConstraint0(version))
  def addOverride(
    org: Organization,
    name: ModuleName,
    version: VersionConstraint0,
    exclusions: Set[(Organization, ModuleName)]
  ): Dependency = {
    val key = DependencyManagement.Key(org, name, Type.jar, Classifier.empty)
    val values = DependencyManagement.Values(
      Configuration.empty,
      version,
      MinimizedExclusions(exclusions),
      optional0 = None
    )
    addOverride(key, values)
  }
  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def addOverride(
    org: Organization,
    name: ModuleName,
    version: String,
    exclusions: Set[(Organization, ModuleName)]
  ): Dependency =
    addOverride(org, name, VersionConstraint0(version), exclusions)
  def addOverrides(
    entries: Seq[(DependencyManagement.Key, DependencyManagement.Values)]
  ): Dependency =
    copy(
      overridesMap = Overrides.add(
        overridesMap,
        Overrides(DependencyManagement.add(Map.empty, entries))
      )
    )
  def addOverrides(newOverrides: Overrides): Dependency =
    copy(overridesMap = Overrides.add(overridesMap, newOverrides))

  def isVariantAttributesBased: Boolean =
    variantSelector match {
      case _: VariantSelector.ConfigurationBased => false
      case _: VariantSelector.AttributesBased    => true
    }
  def addVariantAttributes(attributes: (String, VariantSelector.VariantMatcher)*): Dependency = {
    val (attr, force) = variantSelector match {
      case c: VariantSelector.ConfigurationBased =>
        (VariantSelector.AttributesBased(), true)
      case a: VariantSelector.AttributesBased =>
        (a, false)
    }
    if (attributes.isEmpty && !force)
      this
    else
      copy(variantSelector = attr.addAttributes(attributes: _*))
  }

  private[core] def copy0(
    module: Module,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    attributes: Attributes
  ) = Dependency(
    module,
    versionConstraint,
    variantSelector,
    minimizedExclusions,
    Publication(publication.name, attributes.`type`, publication.ext, attributes.classifier),
    optional0,
    transitive,
    deprecatedOverrides,
    deprecatedBoms,
    bomDependencies,
    overridesMap,
    endorseStrictVersions
  )

  lazy val clearExclusions: Dependency =
    if (minimizedExclusions.isEmpty) this
    else copy(minimizedExclusions = MinimizedExclusions.zero)
  lazy val clearOverrides: Dependency =
    if (overridesMap.isEmpty) this
    else copy(overridesMap = Overrides.empty)
  lazy val clearVersion: Dependency =
    if (versionConstraint.asString.isEmpty) this
    else copy(versionConstraint = VersionConstraint0.empty)
  lazy val depManagementKey: DependencyManagement.Key =
    DependencyManagement.Key(
      module.organization,
      module.name,
      if (publication.`type`.isEmpty) Type.jar else publication.`type`,
      publication.classifier
    )
  lazy val hasProperties =
    module.hasProperties ||
    versionConstraint.asString.indexOf("${") >= 0 ||
    publication.attributesHaveProperties ||
    (variantSelector match {
      case c: VariantSelector.ConfigurationBased => c.configuration.value.indexOf("${") >= 0
      case _: VariantSelector.AttributesBased    => false
    }) ||
    minimizedExclusions.hasProperties

  def repr: String = {
    val lines = Seq.newBuilder[String]
    lines += s"${module.repr}:${versionConstraint.asString}"
    lines += s"variantSelector: ${variantSelector.repr}"
    if (!minimizedExclusions.isEmpty)
      lines += minimizedExclusions.repr
    if (!publication.isEmpty)
      lines += s"publication: $publication"
    if (optional0.contains(true))
      lines += "optional"
    if (!transitive)
      lines += "non-transitive"
    if (deprecatedOverrides.nonEmpty)
      lines += "overrides (deprecated): non-empty"
    if (deprecatedBoms.nonEmpty)
      lines += "boms (deprecated): non-empty"
    if (bomDependencies.nonEmpty) {
      lines += "BOM deps:"
      for (bomDep <- bomDependencies)
        lines += s"  ${bomDep.repr}"
    }
    if (overridesMap.nonEmpty)
      lines += overridesMap.repr
    if (endorseStrictVersions)
      lines += "endorseStrictVersions"
    lines.result().mkString("\n")
  }

  // Overriding toString to be backwards compatible with Set-based exclusion representation
  override def toString(): String = {
    val optionalString = optional0 match {
      case None        => "false"
      case Some(true)  => "true"
      case Some(false) => "Some(false)"
    }
    var fields = Seq(
      module.toString,
      versionConstraint.asString,
      variantSelector.asConfiguration.map(_.toString).getOrElse(variantSelector.repr),
      minimizedExclusions.toSet().toString,
      publication.toString,
      optionalString,
      transitive.toString
    )
    fields =
      if (overridesMap.isEmpty) fields
      else fields :+ overridesMap.flatten.toMap.toString
    fields =
      if (deprecatedBoms.isEmpty) fields
      else fields :+ deprecatedBoms.toString
    fields =
      if (bomDependencies.isEmpty) fields
      else fields :+ bomDependencies.map { bomDep =>
        Seq(
          bomDep.module,
          bomDep.versionConstraint.asString,
          bomDep.config,
          bomDep.forceOverrideVersions
        ).mkString("BomDependency(", ", ", ")")
      }.toString
    if (endorseStrictVersions)
      fields = fields :+ endorseStrictVersions.toString
    s"Dependency(${fields.mkString(", ")})"
  }
}

object Dependency {

  private[coursier] val instanceCache: ConcurrentMap[Dependency, Dependency] =
    coursier.util.Cache.createCache()

  // Intern instances so that structurally equal dependencies share a single instance
  // (`Dependency(...)` returns the same object for equal inputs). The `new Dependency(...)`
  // constructor does not intern, so all `apply` overloads route through this.
  def apply(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional0: Option[Boolean],
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency],
    overridesMap: Overrides,
    endorseStrictVersions: Boolean
  ): Dependency =
    // TODO benchmark with/without this
    coursier.util.Cache.cacheMethod(instanceCache)(
      new Dependency(
        module,
        versionConstraint,
        variantSelector,
        minimizedExclusions,
        publication,
        optional0,
        transitive,
        overrides,
        boms,
        bomDependencies,
        overridesMap,
        endorseStrictVersions
      )
    )

  def apply(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional0: Option[Boolean],
    transitive: Boolean
  ): Dependency =
    apply(
      module,
      versionConstraint,
      variantSelector,
      minimizedExclusions,
      publication,
      optional0,
      transitive,
      Map.empty[DependencyManagement.Key, DependencyManagement.Values],
      Nil: Seq[(Module, String)],
      Nil: Seq[BomDependency],
      Overrides.empty,
      endorseStrictVersions = false
    )

  @deprecated("Use the override accepting an Option[Boolean] instead", "2.1.25")
  def apply(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency],
    overridesMap: Overrides,
    endorseStrictVersions: Boolean
  ): Dependency =
    apply(
      module,
      versionConstraint,
      variantSelector,
      minimizedExclusions,
      publication,
      Some(optional),
      transitive,
      overrides,
      boms,
      bomDependencies,
      overridesMap,
      endorseStrictVersions
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency],
    overridesMap: Overrides
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides,
      boms,
      bomDependencies,
      overridesMap,
      endorseStrictVersions = false
    )

  def apply(
    module: Module,
    version: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency]
  ): Dependency =
    Dependency(
      module,
      version,
      variantSelector,
      minimizedExclusions,
      publication,
      Some(optional),
      transitive,
      Map.empty[DependencyManagement.Key, DependencyManagement.Values],
      boms,
      bomDependencies,
      Overrides(overrides),
      endorseStrictVersions = false
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)],
    bomDependencies: Seq[BomDependency]
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides,
      boms,
      bomDependencies
    )

  def apply(
    module: Module,
    version: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)]
  ): Dependency =
    Dependency(
      module,
      version,
      variantSelector,
      minimizedExclusions,
      publication,
      Some(optional),
      transitive,
      Map.empty[DependencyManagement.Key, DependencyManagement.Values],
      boms,
      Nil,
      Overrides(overrides),
      endorseStrictVersions = false
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map,
    boms: Seq[(Module, String)]
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides,
      boms
    )

  def apply(
    module: Module,
    version: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map
  ): Dependency =
    Dependency(
      module,
      version,
      variantSelector,
      minimizedExclusions,
      publication,
      Some(optional),
      transitive,
      Map.empty[DependencyManagement.Key, DependencyManagement.Values],
      Nil,
      Nil,
      Overrides(overrides),
      endorseStrictVersions = false
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean,
    overrides: DependencyManagement.Map
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive,
      overrides
    )

  def apply(
    module: Module,
    version: VersionConstraint0,
    variantSelector: VariantSelector,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ): Dependency =
    Dependency(
      module,
      version,
      variantSelector,
      minimizedExclusions,
      publication,
      Some(optional),
      transitive,
      Map.empty[DependencyManagement.Key, DependencyManagement.Values],
      Nil,
      Nil,
      Overrides.empty,
      endorseStrictVersions = false
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String,
    configuration: Configuration,
    minimizedExclusions: MinimizedExclusions,
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      minimizedExclusions,
      publication,
      optional,
      transitive
    )

  def apply(
    module: Module,
    versionConstraint: VersionConstraint0,
    variantSelector: VariantSelector,
    exclusions: Set[(Organization, ModuleName)],
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ): Dependency =
    Dependency(
      module,
      versionConstraint,
      variantSelector,
      MinimizedExclusions(exclusions),
      publication,
      optional,
      transitive
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String,
    configuration: Configuration,
    exclusions: Set[(Organization, ModuleName)],
    publication: Publication,
    optional: Boolean,
    transitive: Boolean
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      exclusions,
      publication,
      optional,
      transitive
    )

  def apply(
    module: Module,
    version: VersionConstraint0
  ): Dependency =
    Dependency(
      module,
      version,
      VariantSelector.emptyConfiguration,
      MinimizedExclusions.zero,
      Publication("", Type.empty, Extension.empty, Classifier.empty),
      optional0 = None,
      transitive = true
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version)
    )

  def apply(
    module: Module,
    version: VersionConstraint0,
    variantSelector: VariantSelector,
    exclusions: Set[(Organization, ModuleName)],
    attributes: Attributes,
    optional0: Option[Boolean],
    transitive: Boolean
  ): Dependency =
    Dependency(
      module,
      version,
      variantSelector,
      MinimizedExclusions(exclusions),
      Publication("", attributes.`type`, Extension.empty, attributes.classifier),
      optional0,
      transitive
    )

  def apply(
    module: Module,
    version: VersionConstraint0,
    variantSelector: VariantSelector,
    exclusions: Set[(Organization, ModuleName)],
    attributes: Attributes,
    optional: Boolean,
    transitive: Boolean
  ): Dependency =
    Dependency(
      module,
      version,
      variantSelector,
      MinimizedExclusions(exclusions),
      Publication("", attributes.`type`, Extension.empty, attributes.classifier),
      optional,
      transitive
    )

  @deprecated("Use the override accepting a VersionConstraint", "2.1.25")
  def apply(
    module: Module,
    version: String,
    configuration: Configuration,
    exclusions: Set[(Organization, ModuleName)],
    attributes: Attributes,
    optional: Boolean,
    transitive: Boolean
  ): Dependency =
    apply(
      module,
      VersionConstraint0(version),
      VariantSelector.ConfigurationBased(configuration),
      exclusions,
      attributes,
      optional,
      transitive
    )

  def mavenPrefix(module: Module, attributes: Attributes): String =
    if (attributes.isEmpty)
      module.orgName
    else
      s"${module.orgName}:${attributes.packagingAndClassifier}"
}
