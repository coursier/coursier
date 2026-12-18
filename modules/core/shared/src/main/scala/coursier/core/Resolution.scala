package coursier.core

import coursier.core.LazyProperties.{PropertyEntry, PropertyLayer}
import coursier.error.{DependencyError, ParentCycleError, VariantError}
import coursier.util.Artifact
import coursier.version.{
  ConstraintReconciliation,
  Version => Version0,
  VersionConstraint => VersionConstraint0
}
import dataclass.{data, since}

import java.util.concurrent.ConcurrentHashMap
import scala.annotation.tailrec
import scala.collection.compat._
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import java.util.concurrent.atomic.AtomicReferenceArray

object Resolution {

  type ModuleVersion           = (Module, String)
  type ModuleVersionConstraint = (Module, VersionConstraint0)

  def profileIsActive0(
    profile: Profile,
    properties: Map[String, String],
    osInfo: Activation.Os,
    jdkVersion: Option[Version0],
    userActivations: Option[Map[String, Boolean]]
  ): Boolean = {

    val fromUserOrDefault = userActivations match {
      case Some(activations) =>
        activations.get(profile.id)
      case None =>
        profile.activeByDefault
          .filter(identity)
    }

    def fromActivation = profile.activation.isActive(properties, osInfo, jdkVersion)

    fromUserOrDefault.getOrElse(fromActivation)
  }

  @deprecated("Use profileIsActive0 instead", "2.1.25")
  def profileIsActive(
    profile: Profile,
    properties: Map[String, String],
    osInfo: Activation.Os,
    jdkVersion: Option[String],
    userActivations: Option[Map[String, Boolean]]
  ): Boolean =
    profileIsActive0(
      profile,
      properties,
      osInfo,
      jdkVersion.map(Version0(_)),
      userActivations
    )

  /** Get the active profiles of `project`, using the current properties `properties`, and
    * `profileActivations` stating if a profile is active.
    */
  def profiles0(
    project: Project,
    properties: Map[String, String],
    osInfo: Activation.Os,
    jdkVersion: Option[Version0],
    userActivations: Option[Map[String, Boolean]]
  ): Seq[Profile] =
    project.profiles.filter { profile =>
      profileIsActive0(
        profile,
        properties,
        osInfo,
        jdkVersion,
        userActivations
      )
    }

  @deprecated("Use profiles0 instead", "2.1.25")
  def profiles(
    project: Project,
    properties: Map[String, String],
    osInfo: Activation.Os,
    jdkVersion: Option[String],
    userActivations: Option[Map[String, Boolean]]
  ): Seq[Profile] =
    profiles0(
      project,
      properties,
      osInfo,
      jdkVersion.map(Version0(_)),
      userActivations
    )

  def addDependencies(
    deps: Seq[Seq[(Variant, Dependency)]]
  ): Seq[(Variant, Dependency)] = {
    val nonEmpty = deps.filter(_.nonEmpty)
    if (nonEmpty.isEmpty)
      Nil
    else if (nonEmpty.lengthCompare(1) == 0)
      nonEmpty.head
    else {
      val it  = nonEmpty.reverseIterator
      var set = Set.empty[DependencyManagement.Key]
      var acc = Seq.empty[(Variant, Dependency)]
      while (it.hasNext) {
        val deps0 = it.next()
        val deps =
          if (set.isEmpty) deps0
          else
            deps0.filter {
              case (_, dep) =>
                !set(DependencyManagement.Key.from(dep))
            }
        acc = if (acc.isEmpty) deps else acc ++ deps
        if (it.hasNext)
          set = set ++ deps.map { case (_, dep) => DependencyManagement.Key.from(dep) }
      }

      acc
    }
  }
  @deprecated
  def hasProps(s: String): Boolean = PropertyExpr.parse(s).hasProperties

  @deprecated("Not used by coursier any more", "2.1.25")
  def substituteProps(s: String, properties: Map[String, String]): String =
    substituteProps(s, properties, trim = false)

  @deprecated("Not used by coursier any more", "2.1.25")
  def substituteProps(s: String, properties: Map[String, String], trim: Boolean): String =
    PropertyExpr.parse(s).substitute(PropertyValueLookup.fromMap(properties), trim)

  private[core] def withProperties0(
    dependencies: Seq[(Variant, Dependency)],
    properties: PropertiesWrapper
  ): Seq[(Variant, Dependency)] =
    dependencies.map(withProperties(_, properties))

  @deprecated("Use withProperties0 instead", "2.1.25")
  def withProperties(
    dependencies: Seq[(Configuration, Dependency)],
    properties: Map[String, String]
  ): Seq[(Configuration, Dependency)] =
    withProperties0(
      dependencies.map {
        case (config, dep) =>
          (Variant.Configuration(config), dep)
      },
      new PropertiesWrapper(properties)
    ).map {
      case (c: Variant.Configuration, dep) =>
        (c.configuration, dep)
      case (_: Variant.Attributes, _) =>
        sys.error("Deprecated method doesn't support Gradle Module variants")
    }

  private[core] final class PropertiesWrapper(val properties: Map[String, String]) {
    val lookup              = PropertyValueLookup.fromMap(properties)
    val substitutionTrimmed = new PropertyExpr.Substitution(lookup, true)
    val substitution        = new PropertyExpr.Substitution(lookup, false)
  }

  private def withProperties(
    map: DependencyManagement.GenericMap,
    properties: PropertiesWrapper
  ): Option[DependencyManagement.Map] =
    map match {
      // GenericMap only has these type arguments
      case im: scala.collection.immutable.Map[
            DependencyManagement.Key @unchecked,
            DependencyManagement.Values @unchecked
          ] if !map.keysIterator.exists(_.hasProperties) =>
        var changed = false
        val b = im.transform { (k, v) =>
          val v0 = withProperties(v, properties)
          if (!changed && (v0 != v))
            changed = true
          v0
        }
        if (changed) Some(b)
        else None

      case _ =>
        val b       = new java.util.HashMap[DependencyManagement.Key, DependencyManagement.Values]()
        var changed = false

        // Substituting properties in a key can make it equal to another entry's key, and only the
        // first of the two ends up in the map (the other one merely fills its empty fields, via
        // `orElse`). Which one comes first must not depend on the iteration order of `map`, that
        // is on the hash codes of its keys: add the entries that need no substitution in their key
        // first, then the remaining ones in a fixed order.
        val keysWithProperties =
          List.newBuilder[(DependencyManagement.Key, DependencyManagement.Values)]

        val it = map.iterator
        while (it.hasNext) {
          val kv = it.next()
          if (kv._1.hasProperties)
            keysWithProperties += kv
          else {
            val v0 = withProperties(kv._2, properties)

            if (!changed && (v0 != kv._2))
              changed = true

            // no collision possible here, the keys are those of `map` and are left as is
            b.put(kv._1, v0)
          }
        }

        for (kv <- keysWithProperties.result().sortBy(_._1.repr)) {
          val (k0, v0) = withPropertiesEntry(kv, properties)

          if (!changed && (k0 != kv._1 || v0 != kv._2))
            changed = true

          val existing = b.get(k0)
          if (existing == null)
            b.put(k0, v0)
          else
            b.put(k0, existing.orElse(v0))
        }

        if (changed)
          // convert java.util.HashMap -> scala immutable.Map
          Some(b.asScala.toMap)
        else
          None
    }

  private def withProperties(
    overrides: Overrides,
    properties: PropertiesWrapper
  ): Overrides = {
    val entries = overrides.propertyEntries
    if (entries.isEmpty)
      overrides
    else
      overrides.map match {
        case im: scala.collection.immutable.Map[
              DependencyManagement.Key @unchecked,
              DependencyManagement.Values @unchecked
            ] =>
          val valsArr = entries.valsOnlyWithProperties
          val keysArr = entries.keysWithProperties
          var acc     = im
          var changed = false
          var eh      = 0

          var i = 0
          while (i < valsArr.length) {
            val kv = valsArr(i)
            val v0 = withProperties(kv._2, properties)
            if (v0 != kv._2) {
              if (!changed) {
                eh = overrides.entriesHash
                changed = true
              }
              eh -= Overrides.entryHash(kv._1, kv._2)
              if (v0.isEmpty)
                acc = acc - kv._1
              else {
                eh += Overrides.entryHash(kv._1, v0)
                acc = acc.updated(kv._1, v0)
              }
            }
            i += 1
          }

          if (keysArr.nonEmpty) {
            var firstChangedIdx                                                     = -1
            var firstSubst: (DependencyManagement.Key, DependencyManagement.Values) = null
            i = 0
            while (i < keysArr.length && firstChangedIdx < 0) {
              val kv    = keysArr(i)
              val subst = withPropertiesEntry(kv, properties)
              if ((subst ne kv) && (subst._1 != kv._1 || subst._2 != kv._2)) {
                firstChangedIdx = i
                firstSubst = subst
              }
              i += 1
            }

            if (firstChangedIdx >= 0) {
              if (!changed) {
                eh = overrides.entriesHash
                changed = true
              }
              // Substituting properties in a key can make it equal to another entry's key, and
              // only the first of the two ends up in the map (the other one merely fills its empty
              // fields, via `orElse`). Remove all key-property entries first so non-key-property
              // entries take precedence, then re-insert in deterministic `key.repr` order.
              i = 0
              while (i < keysArr.length) {
                val kv = keysArr(i)
                eh -= Overrides.entryHash(kv._1, kv._2)
                acc = acc - kv._1
                i += 1
              }
              i = 0
              while (i < keysArr.length) {
                val (k0, v0) =
                  if (i < firstChangedIdx) keysArr(i)
                  else if (i == firstChangedIdx) firstSubst
                  else withPropertiesEntry(keysArr(i), properties)
                val existing = acc.getOrElse(k0, null)
                val merged =
                  if (existing == null) v0
                  else existing.orElse(v0)
                if (existing != null)
                  eh -= Overrides.entryHash(k0, existing)
                if (merged.isEmpty) {
                  if (existing != null)
                    acc = acc - k0
                }
                else {
                  eh += Overrides.entryHash(k0, merged)
                  acc = acc.updated(k0, merged)
                }
                i += 1
              }
            }
          }

          if (!changed) overrides
          else Overrides.makeWithEntriesHash(acc, overrides.mayContainGlobal, eh)

        case _ =>
          overrides.mapMap(withProperties(_, properties))
      }
  }

  private def withPropertiesEntry(
    entry: (DependencyManagement.Key, DependencyManagement.Values),
    properties: PropertiesWrapper
  ): (DependencyManagement.Key, DependencyManagement.Values) = {

    val (key, values) = entry
    val newKey        = key.map(properties.substitution)
    val newValues =
      values.mapButVersion(properties.substitution).mapVersion(properties.substitutionTrimmed)
    if ((newKey eq key) && (newValues eq values))
      entry
    else (newKey, newValues)
  }
  private def withProperties(
    values: DependencyManagement.Values,
    properties: PropertiesWrapper
  ): DependencyManagement.Values =
    values.mapButVersion(properties.substitution).mapVersion(properties.substitutionTrimmed)

  /** Substitutes `properties` in `dependencies`.
    */
  private def withProperties(
    variantDep: (Variant, Dependency),
    properties: PropertiesWrapper
  ): (Variant, Dependency) = {

    val (variant, dep) = variantDep
    val variantHasProps = variant match {
      case c: Variant.Configuration => c.configuration.value.indexOf("${") >= 0
      case _: Variant.Attributes    => false
    }

    if (variantHasProps || dep.hasProperties) {
      val newVersion =
        if (dep.parsedVersionConstraint.hasProperties) {
          val v = properties.substitutionTrimmed.applyWithPropertyExpr(dep.parsedVersionConstraint)
          if (v == dep.versionConstraint.asString) dep.versionConstraint
          else VersionConstraint0(v)
        }
        else
          dep.versionConstraint

      val newModule =
        if (dep.module.hasProperties) {
          val newOrg  = dep.module.organization.map(properties.substitution)
          val newName = dep.module.name.map(properties.substitution)
          if (newOrg == dep.module.organization && newName == dep.module.name) dep.module
          else dep.module.copy(organization = newOrg, name = newName)
        }
        else dep.module

      val newType =
        if (dep.publication.`type`.value.indexOf("${") >= 0)
          dep.publication.`type`.map(properties.substitution)
        else dep.publication.`type`
      val newClassifier =
        if (dep.publication.classifier.value.indexOf("${") >= 0)
          dep.publication.classifier.map(properties.substitution)
        else dep.publication.classifier

      val newVariantSelector = dep.variantSelector match {
        case c: VariantSelector.ConfigurationBased
            if c.configuration.value.indexOf("${") >= 0 =>
          val newCfg = c.configuration.map(properties.substitution)
          if (newCfg == c.configuration) c
          else VariantSelector.ConfigurationBased(newCfg)
        case other => other
      }

      val newExclusions =
        if (dep.minimizedExclusions.hasProperties)
          dep.minimizedExclusions.map(properties.substitution)
        else dep.minimizedExclusions

      val dep0 =
        if (
          (newModule eq dep.module) &&
          newType == dep.publication.`type` &&
          newClassifier == dep.publication.classifier &&
          (newVariantSelector eq dep.variantSelector) &&
          (newExclusions eq dep.minimizedExclusions)
        )
          if (newVersion eq dep.versionConstraint) dep
          else dep.withVersionConstraintConserve(newVersion)
        else
          dep
            .withVersionConstraintConserve(newVersion)
            .copy0(
              module = newModule,
              attributes = Attributes(newType, newClassifier),
              variantSelector = newVariantSelector,
              minimizedExclusions = newExclusions
            )

      val finalVariant =
        if (variantHasProps)
          variant match {
            case x: Variant.Configuration =>
              val newConfig = x.configuration.map(properties.substitution)
              if (newConfig == x.configuration) variant
              else Variant.Configuration(newConfig)
            case _ => variant
          }
        else variant

      // FIXME The content of the optional tag may also be a property in
      // the original POM. Maybe not parse it that earlier?
      if ((finalVariant eq variant) && (dep0 eq dep)) variantDep
      else finalVariant -> dep0
    }
    else
      variantDep
  }

  /** Merge several dependencies, solving version constraints of duplicated modules.
    *
    * Returns the conflicted dependencies, and the merged others.
    */
  def merge0(
    dependencies: Seq[Dependency],
    forceVersions: Map[Module, VersionConstraint0],
    reconciliation: Option[Module => ConstraintReconciliation],
    preserveOrder: Boolean = false
  ): (Seq[Dependency], Seq[Dependency], Map[Module, VersionConstraint0]) = {
    if (dependencies.isEmpty)
      (Vector.empty, Vector.empty, Map.empty)
    else {
      def reconcilerByMod(mod: Module): ConstraintReconciliation =
        reconciliation match {
          case Some(f) => f(mod)
          case _       => ConstraintReconciliation.Default
        }

      // Performance sensitive, hence the use of mutable maps
      val byModule = new java.util.LinkedHashMap[Module, mutable.ArrayBuffer[Dependency]]()
      var constraints: mutable.HashMap[Module, mutable.ArrayBuffer[VersionConstraint0]] = null

      val depIt = dependencies.iterator
      while (depIt.hasNext) {
        val dep = depIt.next()
        if (dep.overridesMap.mayContainGlobal) {
          val globalEntries = dep.overridesMap.globalVersionConstraints
          if (globalEntries.nonEmpty) {
            if (constraints == null)
              constraints = new mutable.HashMap[Module, mutable.ArrayBuffer[VersionConstraint0]]()
            val it = globalEntries.iterator
            while (it.hasNext) {
              val (mod, constraint) = it.next()
              val b = constraints.getOrElseUpdate(
                mod,
                mutable.ArrayBuffer[VersionConstraint0]()
              )
              b += constraint
            }
          }
        }
        val mod = dep.module
        var buf = byModule.get(mod)
        if (buf == null) {
          buf = new mutable.ArrayBuffer[Dependency](4)
          byModule.put(mod, buf)
        }
        buf += dep
      }

      val hasForceVersions = forceVersions.nonEmpty
      val hasWildcardForce = hasForceVersions && forceVersions.keysIterator.exists { m =>
        m.organization == Organization("*") || m.name == ModuleName("*")
      }

      val conflictsB = Vector.newBuilder[Dependency]
      val mergedB    = Vector.newBuilder[Dependency]
      val versionsB  = Map.newBuilder[Module, VersionConstraint0]

      val entryIt = byModule.entrySet().iterator()
      while (entryIt.hasNext) {
        val entry   = entryIt.next()
        val module  = entry.getKey
        val depsBuf = entry.getValue

        val forcedVersionOpt =
          if (!hasForceVersions) None
          else {
            val exact = forceVersions.get(module)
            if (exact.isDefined || !hasWildcardForce) exact
            else
              forceVersions.get(module.copy(organization = Organization("*")))
                .orElse(forceVersions.get(module.copy(name = ModuleName("*"))))
          }

        forcedVersionOpt match {
          case Some(forcedVersion) =>
            var i = 0
            val n = depsBuf.size
            while (i < n) {
              mergedB += depsBuf(i).withVersionConstraintConserve(forcedVersion)
              i += 1
            }
            versionsB += (module -> forcedVersion)

          case None =>
            val fromConstraints =
              if (constraints == null) null
              else constraints.getOrElse(module, null)
            val n = depsBuf.size
            if (n == 1 && (fromConstraints == null || fromConstraints.isEmpty)) {
              val dep = depsBuf(0)
              mergedB += dep
              versionsB += (module -> dep.versionConstraint)
            }
            else {
              val firstVer = depsBuf(0).versionConstraint
              var allSame  = true
              var i        = 1
              while (allSame && i < n) {
                if (depsBuf(i).versionConstraint != firstVer)
                  allSame = false
                i += 1
              }
              if (allSame && fromConstraints != null) {
                var j = 0
                val m = fromConstraints.size
                while (allSame && j < m) {
                  if (fromConstraints(j) != firstVer)
                    allSame = false
                  j += 1
                }
              }

              val reconciler = reconcilerByMod(module)
              val isStandardReconciler =
                reconciler == ConstraintReconciliation.Default ||
                reconciler == ConstraintReconciliation.Relaxed ||
                reconciler == ConstraintReconciliation.Strict ||
                reconciler == ConstraintReconciliation.SemVer

              if (allSame && isStandardReconciler && firstVer.isValid) {
                mergedB ++= depsBuf
                versionsB += (module -> firstVer)
              }
              else {
                val versions0: Seq[VersionConstraint0] =
                  if (isStandardReconciler) {
                    val seen = new mutable.ArrayBuffer[VersionConstraint0](4)
                    var k    = 0
                    while (k < n) {
                      val v = depsBuf(k).versionConstraint
                      if (!seen.contains(v))
                        seen += v
                      k += 1
                    }
                    if (fromConstraints != null) {
                      var j = 0
                      val m = fromConstraints.size
                      while (j < m) {
                        val v = fromConstraints(j)
                        if (!seen.contains(v))
                          seen += v
                        j += 1
                      }
                    }
                    seen.toVector
                  }
                  else {
                    val versionsB0 = Vector.newBuilder[VersionConstraint0]
                    var k          = 0
                    while (k < n) {
                      versionsB0 += depsBuf(k).versionConstraint
                      k += 1
                    }
                    if (fromConstraints != null)
                      versionsB0 ++= fromConstraints
                    versionsB0.result()
                  }

                reconciler.reconcile(versions0) match {
                  case Some(version) =>
                    var k = 0
                    while (k < n) {
                      mergedB += depsBuf(k).withVersionConstraintConserve(version)
                      k += 1
                    }
                    versionsB += (module -> version)
                  case None =>
                    conflictsB ++= depsBuf
                }
              }
            }
        }
      }

      (conflictsB.result(), mergedB.result(), versionsB.result())
    }
  }

  @deprecated("", "2.1.25")
  def merge(
    dependencies: Seq[Dependency],
    forceVersions: Map[Module, String],
    reconciliation: Option[Module => coursier.core.Reconciliation],
    preserveOrder: Boolean = false
  ): (Seq[Dependency], Seq[Dependency], Map[Module, String]) = {
    val (a, b, c) = merge0(
      dependencies,
      forceVersions.map {
        case (mod, ver) =>
          (mod, VersionConstraint0(ver))
      },
      reconciliation.map { f => mod =>
        ConstraintReconciliation(f(mod).id).getOrElse {
          sys.error("Cannot happen")
        }
      },
      preserveOrder
    )
    (
      a,
      b,
      c.map {
        case (mod, ver) =>
          (mod, ver.asString)
      }
    )
  }

  private def dictForOverrideMapImpl(
    rawOverrides: Overrides,
    versionsGrouped: Map[DependencyManagement.Key, Seq[(Variant, Dependency)]],
    forceDepMgmtVersions: Boolean,
    keptDependencyManagement: Overrides
  ): Overrides = {
    val versions =
      if (forceDepMgmtVersions) Map.empty[DependencyManagement.Key, Seq[String]]
      else
        versionsGrouped.collect {
          case (k, l)
              if !rawOverrides.contains(k) && l.exists(_._2.versionConstraint.asString.nonEmpty) =>
            k -> l.map(_._2.versionConstraint.asString).filter(_.nonEmpty)
        }
    val hasVersions = versions.nonEmpty
    val map = keptDependencyManagement
      .transform {
        case (k, v) =>
          val clearVersion = hasVersions && {
            val vs = versions.getOrElse(k, null)
            vs != null && vs.exists(_ != v.versionConstraint.asString)
          }
          val newConfig  = Configuration.empty
          val newVersion = if (clearVersion) VersionConstraint0.empty else v.versionConstraint
          val values =
            if (
              v.config != newConfig ||
              v.versionConstraint != newVersion ||
              v.optional0.contains(true)
            )
              DependencyManagement.Values(
                newConfig,
                newVersion,
                v.minimizedExclusions,
                optional0 = None
              )
            else
              v
          values
      }
    Overrides.add(
      rawOverrides,
      map
    )

  }

  /** Applies `dependencyManagement` to `dependencies`.
    *
    * Fill empty version / scope / exclusions, for dependencies found in `dependencyManagement`.
    */
  def depsWithDependencyManagement0(
    rawDependencies: Seq[(Variant, Dependency)],
    properties: Map[String, String],
    rawOverridesOpt: Option[Overrides],
    rawDependencyManagement: Overrides,
    forceDepMgmtVersions: Boolean,
    keepVariant: Variant => Boolean
  ): Seq[(Variant, Dependency)] =
    depsWithDependencyManagement0(
      rawDependencies,
      properties,
      rawOverridesOpt,
      rawDependencyManagement,
      forceDepMgmtVersions,
      ignoreOptionalFromDepMgmt = false,
      keepVariant
    )

  def depsWithDependencyManagement0(
    rawDependencies: Seq[(Variant, Dependency)],
    properties: Map[String, String],
    rawOverridesOpt: Option[Overrides],
    rawDependencyManagement: Overrides,
    forceDepMgmtVersions: Boolean,
    ignoreOptionalFromDepMgmt: Boolean,
    keepVariant: Variant => Boolean
  ): Seq[(Variant, Dependency)] =
    if (rawDependencies.isEmpty) Nil
    else {
      val propertiesWrapper    = new PropertiesWrapper(properties)
      val dependencies         = withProperties0(rawDependencies, propertiesWrapper)
      val overridesOpt         = rawOverridesOpt.map(withProperties(_, propertiesWrapper))
      val dependencyManagement = withProperties(rawDependencyManagement, propertiesWrapper)

      // See http://maven.apache.org/guides/introduction/introduction-to-dependency-mechanism.html#Dependency_Management

      lazy val versionsGrouped: Map[DependencyManagement.Key, Seq[(Variant, Dependency)]] =
        dependencies
          .filter {
            case (variant, _) =>
              variant.isEmpty || keepVariant(variant)
          }
          .groupBy(_._2.depManagementKey)
      lazy val keptDependencyManagement =
        dependencyManagement.filterByKeepVariant(keepVariant)
      lazy val dictForOverridesOpt = rawOverridesOpt.map { rawOverrides =>
        if (keptDependencyManagement.isEmpty)
          rawOverrides
        else {
          val key = (
            "dictForOverridesOpt",
            versionsGrouped,
            forceDepMgmtVersions,
            keptDependencyManagement
          )
          // Performance hotspot, we repeat this operation with the same inputs so memoisation is beneficial
          // But `rawOverrides` is typically a large HashMap, so if that were include in the key of a global
          // cache the equality check before confirming a cache hit is rather large. Instead, we have host
          // the cache _within_ `rawOverrides`. In practice we get the same instance here for many dependencies
          // and cache hits are more common that misses.
          rawOverrides.cached(key)(dictForOverrideMapImpl(
            rawOverrides,
            versionsGrouped,
            forceDepMgmtVersions,
            keptDependencyManagement
          ))
        }
      }
      val overridesMapOrEmpty = overridesOpt.getOrElse(Overrides.empty).map
      val depMgmtMap          = dependencyManagement.map
      val hasOverrides        = overridesOpt.isDefined
      val nonEmptyDictForOverridesOpt =
        dictForOverridesOpt.filter(_.nonEmpty)

      dependencies.map {
        case variantDep @ (variant0, dep0) =>
          var variant      = variant0
          var newVersion   = dep0.versionConstraint
          var newExcl      = dep0.minimizedExclusions
          var newOptional  = dep0.optional0
          var newOverrides = dep0.overridesMap

          val key           = dep0.depManagementKey
          val fromOverrides = if (hasOverrides) overridesMapOrEmpty.getOrElse(key, null) else null
          val fromDepMgmt   = depMgmtMap.getOrElse(key, null)
          val mgmtValues =
            if (fromOverrides == null) fromDepMgmt
            else if (fromDepMgmt == null) fromOverrides
            else fromOverrides.orElse(fromDepMgmt)

          if (mgmtValues != null) {
            val useManagedVersion = mgmtValues.versionConstraint.asString.nonEmpty && (
              forceDepMgmtVersions ||
              !hasOverrides ||
              newVersion.asString.isEmpty ||
              fromOverrides != null
            )
            if (useManagedVersion)
              newVersion = mgmtValues.versionConstraint

            if (mgmtValues.minimizedExclusions.nonEmpty)
              newExcl = newExcl.join(mgmtValues.minimizedExclusions)
          }

          if (fromDepMgmt != null) {
            if (fromDepMgmt.config.nonEmpty && variant.isEmpty)
              variant = Variant.Configuration(fromDepMgmt.config)

            if (
              !ignoreOptionalFromDepMgmt &&
              fromDepMgmt.optional0.contains(true) &&
              !newOptional.contains(true)
            )
              newOptional = fromDepMgmt.optional0
          }

          if (nonEmptyDictForOverridesOpt.isDefined) {
            val dictForOverrides = nonEmptyDictForOverridesOpt.get
            val updatedOverrides =
              if (newOverrides.isEmpty) dictForOverrides
              else
                // Memoized for the same reason as `dictForOverridesOpt` above: many dependencies
                // share the same (interned) `overridesMap` instances, making cache hits frequent,
                // while the merge itself requires a full map copy.
                dictForOverrides.cached(("addOverrides", newOverrides)) {
                  Overrides.add(dictForOverrides, newOverrides)
                }
            if (newOverrides != updatedOverrides)
              newOverrides = updatedOverrides
          }

          val dep =
            if (
              newVersion == dep0.versionConstraint &&
              newExcl == dep0.minimizedExclusions &&
              newOptional == dep0.optional0 &&
              newOverrides == dep0.overridesMap
            )
              dep0
            else
              dep0.copy(
                versionConstraint = newVersion,
                minimizedExclusions = newExcl,
                optional0 = newOptional,
                overridesMap = newOverrides
              )

          if ((variant eq variant0) && (dep eq dep0)) variantDep
          else (variant, dep)
      }
    }

  @deprecated("Use depsWithDependencyManagement0 instead", "2.1.25")
  def depsWithDependencyManagement(
    rawDependencies: Seq[(Configuration, Dependency)],
    properties: Map[String, String],
    rawOverridesOpt: Option[Overrides],
    rawDependencyManagement: Overrides,
    forceDepMgmtVersions: Boolean,
    keepVariant: Variant => Boolean
  ): Seq[(Configuration, Dependency)] =
    depsWithDependencyManagement0(
      rawDependencies.map {
        case (config, dep) =>
          (Variant.Configuration(config), dep)
      },
      properties,
      rawOverridesOpt,
      rawDependencyManagement,
      forceDepMgmtVersions,
      keepVariant
    ).map {
      case (c: Variant.Configuration, dep) =>
        (c.configuration, dep)
      case (_: Variant.Attributes, _) =>
        sys.error("Deprecated method doesn't support Gradle Module variants")
    }

  @deprecated(
    "Use the override accepting Overrides and keepConfiguration instead",
    "2.1.23"
  )
  def depsWithDependencyManagement(
    rawDependencies: Seq[(Configuration, Dependency)],
    properties: Map[String, String],
    rawOverridesOpt: Option[DependencyManagement.Map],
    rawDependencyManagement: Seq[(Configuration, Dependency)],
    forceDepMgmtVersions: Boolean
  ): Seq[(Configuration, Dependency)] =
    depsWithDependencyManagement0(
      rawDependencies.map {
        case (config, dep) =>
          (Variant.Configuration(config), dep)
      },
      properties,
      rawOverridesOpt.map(Overrides(_)),
      Overrides(DependencyManagement.addDependencies(Map.empty, rawDependencyManagement)),
      forceDepMgmtVersions,
      keepVariant = (variant: Variant) =>
        variant.asConfiguration.exists { config =>
          config == Configuration.compile ||
          config == Configuration.runtime ||
          config == Configuration.default ||
          config == Configuration.defaultCompile ||
          config == Configuration.defaultRuntime
        }
    ).map {
      case (variant: Variant.Configuration, dep) =>
        (variant.configuration, dep)
      case (other, _) =>
        sys.error("Deprecated method doesn't handle generic variants")
    }

  @deprecated(
    "Use the override accepting an override map, forceDepMgmtVersions, and properties instead",
    "2.1.17"
  )
  def depsWithDependencyManagement(
    dependencies: Seq[(Configuration, Dependency)],
    dependencyManagement: Seq[(Configuration, Dependency)]
  ): Seq[(Configuration, Dependency)] =
    depsWithDependencyManagement0(
      dependencies.map {
        case (config, dep) =>
          (Variant.Configuration(config), dep)
      },
      Map.empty[String, String],
      Option.empty[Overrides],
      Overrides(DependencyManagement.addDependencies(Map.empty, dependencyManagement)),
      forceDepMgmtVersions = false,
      keepVariant = (variant: Variant) =>
        variant.asConfiguration.exists { config =>
          config == Configuration.compile ||
          config == Configuration.default ||
          config == Configuration.defaultCompile
        }
    ).map {
      case (variant: Variant.Configuration, dep) =>
        (variant.configuration, dep)
      case (other, dep) =>
        sys.error("Deprecated method doesn't handle generic variants")
    }

  private def withDefaultConfig(dep: Dependency, defaultConfiguration: Configuration): Dependency =
    if (dep.variantSelector.asConfiguration.exists(_.isEmpty))
      dep.copy(variantSelector = VariantSelector.ConfigurationBased(defaultConfiguration))
    else
      dep

  /** Makes `optional0 = Some(false)` and `optional0 = None` indistinguishable.
    *
    * Both mean the same thing for a dependency in the dependency graph. Keeping them distinct would
    * make the same module appear twice in the dependency set (once with each value), which in turn
    * duplicates it in `minDependencies`, in the trees, in conflicts, etc.
    *
    * `Some(false)` is only meaningful before that, in dependency management, where it allows to
    * override an `optional = true` coming from elsewhere.
    */
  private def withNormalizedOptional(dep: Dependency): Dependency =
    if (dep.optional0.contains(false)) dep.copy(optional0 = None)
    else dep

  private def withMinimizedExclusions(
    dependencies: Seq[(Variant, Dependency)],
    minimizedExclusions: MinimizedExclusions
  ): Seq[(Variant, Dependency)] =
    if (minimizedExclusions.isEmpty)
      dependencies
    else if (minimizedExclusions == MinimizedExclusions.one)
      Nil
    else {
      val b  = Vector.newBuilder[(Variant, Dependency)]
      val it = dependencies.iterator
      while (it.hasNext) {
        val configDep @ (config, dep) = it.next()
        if (minimizedExclusions(dep.module.organization, dep.module.name)) {
          val newExcl = dep.minimizedExclusions.join(minimizedExclusions)
          b += (
            if (newExcl eq dep.minimizedExclusions) configDep
            else config -> dep.copy(minimizedExclusions = newExcl)
          )
        }
      }
      b.result()
    }

  /** Filters `dependencies` with `exclusions`.
    */
  def withExclusions0(
    dependencies: Seq[(Variant, Dependency)],
    exclusions: Set[(Organization, ModuleName)]
  ): Seq[(Variant, Dependency)] =
    if (exclusions.isEmpty) dependencies
    else withMinimizedExclusions(dependencies, MinimizedExclusions(exclusions))

  @deprecated("Use withExclusions0 instead", "2.1.25")
  def withExclusions(
    dependencies: Seq[(Configuration, Dependency)],
    exclusions: Set[(Organization, ModuleName)]
  ): Seq[(Configuration, Dependency)] =
    withExclusions0(
      dependencies.map {
        case (config, dep) =>
          (Variant.Configuration(config), dep)
      },
      exclusions
    ).map {
      case (c: Variant.Configuration, dep) =>
        (c.configuration, dep)
      case (_: Variant.Attributes, _) =>
        sys.error("Deprecated method doesn't support Gradle Module variants")
    }

  def actualConfiguration(
    config: Configuration,
    configurations: Map[Configuration, Seq[Configuration]]
  ): Configuration =
    actualConfiguration(config, configurations.keySet)

  def actualConfiguration(
    config: Configuration,
    configurations: Set[Configuration]
  ): Configuration =
    Parse.withFallbackConfig(config) match {
      case Some((main, fallback)) =>
        if (configurations.contains(main))
          main
        else if (configurations.contains(fallback))
          fallback
        else
          config
      case None => config
    }

  def parentConfigurations(
    actualConfig: Configuration,
    configurations: Map[Configuration, Seq[Configuration]]
  ): Set[Configuration] = {
    @tailrec
    def helper(configs: Set[Configuration], acc: Set[Configuration]): Set[Configuration] =
      if (configs.isEmpty)
        acc
      else if (configs.exists(acc))
        helper(configs -- acc, acc)
      else if (configs.exists(!configurations.contains(_))) {
        val (remaining, notFound) = configs.partition(configurations.contains)
        helper(remaining, acc ++ notFound)
      }
      else {
        val extraConfigs = configs.flatMap(configurations)
        helper(extraConfigs, acc ++ configs)
      }

    helper(Set(actualConfig), Set.empty)
  }

  @deprecated("Unused by coursier, should be removed in the future", "2.1.25")
  def withParentConfigurations(
    config: Configuration,
    configurations: Map[Configuration, Seq[Configuration]]
  ): (Configuration, Set[Configuration]) = {
    val config0 = actualConfiguration(config, configurations)
    (config0, parentConfigurations(config0, configurations))
  }
  private val ProjectProperties: Seq[(String, (Project => String))] =
    Vector(
      // some artifacts seem to require these (e.g. org.jmock:jmock-legacy:2.5.1)
      // although I can find no mention of them in any manual / spec
      "pom.groupId"    -> ((project: Project) => project.module.organization.value),
      "pom.artifactId" -> ((project: Project) => project.module.name.value),
      "pom.version"    -> ((project: Project) => project.actualVersion0.repr),
      // Required by some dependencies too (org.apache.directory.shared:shared-ldap:0.9.19 in particular)
      "groupId"            -> ((project: Project) => project.module.organization.value),
      "artifactId"         -> ((project: Project) => project.module.name.value),
      "version"            -> ((project: Project) => project.actualVersion0.asString),
      "project.groupId"    -> ((project: Project) => project.module.organization.value),
      "project.artifactId" -> ((project: Project) => project.module.name.value),
      "project.version"    -> ((project: Project) => project.actualVersion0.asString),
      "project.packaging"  -> ((project: Project) => project.packagingOpt.getOrElse(Type.jar).value)
    )
  private val ProjectPropertiesMap = ProjectProperties.zipWithIndex.map { case ((k, f), i) =>
    (k, (f, i))
  }.toMap
  private val ProjectWithParentProperties: Seq[(String, (Project => String))] =
    ProjectProperties ++ Vector(
      "project.parent.groupId" -> ((project: Project) => project.parent0.get._1.organization.value),
      "project.parent.artifactId" -> ((project: Project) => project.parent0.get._1.name.value),
      "project.parent.version"    -> ((project: Project) => project.parent0.get._2.asString),
      "parent.groupId"    -> ((project: Project) => project.parent0.get._1.organization.value),
      "parent.artifactId" -> ((project: Project) => project.parent0.get._1.name.value),
      "parent.version"    -> ((project: Project) => project.parent0.get._2.asString)
    )
  private val ProjectWithParentPropertiesMap =
    ProjectWithParentProperties.zipWithIndex.map { case ((k, f), i) => (k, (f, i)) }.toMap

  class StaticProjectPropertiesPropertyLayer(project: Project) extends PropertyLayer {
    private val hasParent = project.parent0.isDefined
    private val templateSeq =
      if (project.parent0.isDefined) ProjectWithParentProperties else ProjectProperties

    private val templateMap =
      if (hasParent) ProjectWithParentPropertiesMap else ProjectPropertiesMap
    private lazy val entries = new AtomicReferenceArray[PropertyEntry](templateSeq.length)

    override def length: Int = templateSeq.length

    override def key(i: Int): String = templateSeq(i)._1

    override def value(i: Int): String = templateSeq(i)._2(project)

    override def tuple(i: Int): (String, String) = (key(i), value(i))

    override def getOrNull(k: String): LazyProperties.PropertyEntry =
      templateMap.getOrElse(k, null) match {
        case null   => null
        case (f, i) => getOrCreateEntry(i)
      }

    private def getOrCreateEntry(i: Int) = {
      val entries = this.entries
      entries.get(i) match {
        case null =>
          val entry = new PropertyEntry(templateSeq(i)._2(project))
          if (!entries.compareAndSet(i, null, entry))
            entries.get(i)
          else
            entry
        case x =>
          x
      }
    }
  }

  private def staticProjectProperties(project: Project): Seq[(String, String)] =
    LazyProperties.merge(Nil, staticProjectPropertiesLayer(project))
  private def staticProjectPropertiesLayer(project: Project): PropertyLayer =
    new StaticProjectPropertiesPropertyLayer(project)

  def projectProperties(project: Project): Seq[(String, String)] =
    LazyProperties.merge(project.properties, staticProjectPropertiesLayer(project))

  /** Parents of `project`, closest first
    *
    * Stops at the first parent already seen in the chain, if any, returning an error describing the
    * cycle along with the parents found until then.
    */
  private def parentsAndCycle(
    project: Project,
    projectCache: ((Module, VersionConstraint0)) => Option[Project]
  ): (Vector[Project], Option[ParentCycleError]) = {

    @tailrec
    def helper(
      current: Project,
      acc: Vector[Project],
      chain: Vector[ModuleVersionConstraint]
    ): (Vector[Project], Option[ParentCycleError]) =
      current.parent0 match {
        case Some(key) if chain.contains(key) =>
          (acc, Some(new ParentCycleError(chain :+ key)))
        case Some(key) =>
          projectCache(key) match {
            case Some(parent) => helper(parent, acc :+ parent, chain :+ key)
            case None         => (acc, None)
          }
        case None =>
          (acc, None)
      }

    helper(
      project,
      Vector.empty,
      Vector((project.module, VersionConstraint0.fromVersion(project.version0)))
    )
  }

  private def parents(
    project: Project,
    projectCache: ((Module, VersionConstraint0)) => Option[Project]
  ): Vector[Project] =
    parentsAndCycle(project, projectCache)._1

  /** Get the dependencies of `project`, knowing that it came from dependency `from` (that is,
    * `from.module == project.module`).
    *
    * Substitute properties, update scopes, apply exclusions, and get extra parameters from
    * dependency management along the way.
    */
  private def finalDependencies(
    from: Dependency,
    project: Project,
    defaultConfiguration: Configuration,
    defaultAttributes: VariantSelector.AttributesBased,
    projectCache: ((Module, VersionConstraint0)) => Option[Project],
    keepProvidedDependencies: Boolean,
    forceDepMgmtVersions: Boolean,
    ignoreOptionalFromDepMgmt: Boolean,
    enableDependencyOverrides: Boolean
  ): Either[DependencyError, Seq[Dependency]] = {

    // section numbers in the comments refer to withDependencyManagement

    val (parents0, parentCycleOpt) = parentsAndCycle(project, projectCache)

    val actualConfigOrError = finalSelector(
      from,
      if (project.variants.isEmpty)
        Some(project.configurations.keySet)
      else
        None,
      defaultConfiguration,
      defaultAttributes
    )

    val configurationsOrVariantOrError = parentCycleOpt.toLeft(()).flatMap { _ =>
      actualConfigOrError
    }.flatMap {
      case c: VariantSelector.ConfigurationBased =>
        Right(Right(parentConfigurations(c.configuration, project.configurations)))
      case attr: VariantSelector.AttributesBased =>
        project.variantFor(attr).map(Left(_))
    }

    configurationsOrVariantOrError match {
      case Left(err) => Left(err)
      case Right(configurationsOrVariant0) =>
        val fromExclusions = from.minimizedExclusions
        if (project.dependencies0.isEmpty || fromExclusions == MinimizedExclusions.one) Right(Nil)
        else {
          val withProvidedOpt =
            if (keepProvidedDependencies) Some(Configuration.provided)
            else None
          val keepConfigOpt = actualConfigOrError match {
            case Right(c: VariantSelector.ConfigurationBased) =>
              Some {
                (
                  c.configuration,
                  project.allConfigurations.get(c.configuration).map(_ ++ withProvidedOpt)
                )
              }
            case Right(_: VariantSelector.AttributesBased) =>
              None
            case Left(_) =>
              None
          }
          val keepVariant: Variant => Boolean = keepConfigOpt match {
            case Some((actualConfig, keepConfigOpt0)) =>
              keepConfigOpt0 match {
                case Some(keep) =>
                  (variant: Variant) =>
                    variant match {
                      case c: Variant.Configuration => keep.contains(c.configuration)
                      case _: Variant.Attributes    => false
                    }
                case None =>
                  (variant: Variant) =>
                    variant match {
                      case c: Variant.Configuration => c.configuration == actualConfig
                      case _: Variant.Attributes    => false
                    }
              }
            case None =>
              // TODO attributes
              (_: Variant) => false
          }

          // Drop dependencies whose scope/variant is statically known not to match either
          // `keepVariant` or `configurationsOrVariant0` (e.g. `test` / `provided` deps when
          // resolving `default(runtime)`), avoiding property substitution and dependency
          // management work on them.
          val candidateDeps0 = project.dependencies0.filter {
            case (c: Variant.Configuration, _) =>
              val cfg = c.configuration
              cfg.isEmpty ||
              cfg.value.indexOf("${") >= 0 ||
              keepVariant(c) ||
              configurationsOrVariant0.exists(_.contains(cfg))
            case (a: Variant.Attributes, _) =>
              a.isEmpty || configurationsOrVariant0.left.exists(_ == a)
          }

          if (candidateDeps0.isEmpty) Right(Nil)
          else {
            val parentProperties0 = LazyProperties.merge(parents0.map(_.properties))

            val projectWithProperties: Project = withFinalProperties(
              project.copy(properties = LazyProperties.merge(parentProperties0, project.properties))
            )

            val candidateDeps = actualConfigOrError match {
              case Right(attr: VariantSelector.AttributesBased) =>
                candidateDeps0.map {
                  case (v: Variant.Attributes, dep) =>
                    val variantSelectorOverride = dep.variantSelector match {
                      case a: VariantSelector.AttributesBased if a.isEmpty =>
                        Some(attr)
                      case _ =>
                        None
                    }
                    val dep0 =
                      variantSelectorOverride.fold(dep)(vs => dep.copy(variantSelector = vs))
                    (v, dep0)
                  case other => other
                }
              case _ => candidateDeps0
            }
            val properties = projectWithProperties.properties.toMap

            // 2.1 & 2.2
            val rawDeps = depsWithDependencyManagement0(
              // 1.7
              candidateDeps,
              properties,
              Option.when(enableDependencyOverrides)(from.overridesMap),
              projectWithProperties.overrides,
              forceDepMgmtVersions = forceDepMgmtVersions,
              ignoreOptionalFromDepMgmt = ignoreOptionalFromDepMgmt,
              keepVariant = keepVariant
            )

            val fromExclusionsEmpty = fromExclusions.isEmpty
            val fromIsOptional      = from.optional0.contains(true)
            val b                   = Vector.newBuilder[Dependency]
            val it                  = rawDeps.iterator
            while (it.hasNext) {
              val (variant0, dep0) = it.next()
              // Dependencies from Maven verify
              //   dep.configuration.isEmpty
              // and expect dep.configuration to be filled here

              val variant: Variant =
                if (variant0.isEmpty)
                  Variant.Configuration(Configuration.compile)
                else
                  variant0

              var keepDep                      = false
              var newSelector: VariantSelector = dep0.variantSelector

              if (dep0.variantSelector.nonEmpty)
                keepDep = variant match {
                  case c: Variant.Configuration =>
                    configurationsOrVariant0.exists(_.contains(c.configuration))
                  case a: Variant.Attributes =>
                    configurationsOrVariant0.left.exists(_ == a)
                }
              else
                keepConfigOpt match {
                  case Some((actualConfig, Some(keep))) =>
                    if (
                      variant match {
                        case c: Variant.Configuration => keep.contains(c.configuration)
                        case _: Variant.Attributes    => false
                      }
                    ) {
                      keepDep = true
                      val depConfig =
                        if (
                          actualConfig == Configuration.test || actualConfig == Configuration.runtime
                        )
                          Configuration.runtime
                        else
                          defaultConfiguration
                      newSelector = VariantSelector.ConfigurationBased(depConfig)
                    }
                  case _ =>
                    keepDep = variant match {
                      case c: Variant.Configuration =>
                        configurationsOrVariant0.exists(_.contains(c.configuration))
                      case a: Variant.Attributes =>
                        configurationsOrVariant0.left.exists(_ == a)
                    }
                }

              if (
                keepDep &&
                (fromExclusionsEmpty || fromExclusions(dep0.module.organization, dep0.module.name))
              ) {
                val newOptional =
                  if (fromIsOptional && !dep0.optional0.contains(true)) Some(true)
                  else if (dep0.optional0.contains(false)) None
                  else dep0.optional0
                val newExcl =
                  if (fromExclusionsEmpty) dep0.minimizedExclusions
                  else dep0.minimizedExclusions.join(fromExclusions)

                val dep =
                  if (
                    newOptional == dep0.optional0 &&
                    newSelector == dep0.variantSelector &&
                    (newExcl eq dep0.minimizedExclusions)
                  )
                    dep0
                  else
                    dep0.copy(
                      optional0 = newOptional,
                      variantSelector = newSelector,
                      minimizedExclusions = newExcl
                    )
                b += dep
              }
            }
            Right(b.result())
          }
        }
    }
  }

  /** Default dependency filter used during resolution.
    *
    * Does not follow optional dependencies.
    */
  def defaultFilter(dep: Dependency): Boolean =
    !dep.optional0.contains(true)

  // Same types as sbt, see
  // https://github.com/sbt/sbt/blob/47cd001eea8ef42b7c1db9ffdf48bec16b8f733b/main/src/main/scala/sbt/Defaults.scala#L227
  // https://github.com/sbt/librarymanagement/blob/bb2c73e183fa52e2fb4b9ae7aca55799f3ff6624/ivy/src/main/scala/sbt/internal/librarymanagement/CustomPomParser.scala#L79
  val defaultTypes = Set[Type](
    Type.jar,
    Type.testJar,
    Type.bundle,
    Type.Exotic.mavenPlugin,
    Type.Exotic.eclipsePlugin,
    Type.Exotic.hk2,
    Type.Exotic.orbit,
    Type.Exotic.scalaJar,
    Type.Exotic.klib
  )

  def overrideScalaModule(sv: VersionConstraint0): Dependency => Dependency =
    overrideScalaModule(sv, Organization("org.scala-lang"))

  @deprecated("Use the override accepting a VersionConstraint instead", "2.1.25")
  def overrideScalaModule(sv: String): Dependency => Dependency =
    overrideScalaModule(VersionConstraint0(sv))

  def overrideScalaModule(
    sv: VersionConstraint0,
    scalaOrg: Organization
  ): Dependency => Dependency = {
    val sbv = sv.asString.split('.').take(2).mkString(".")
    val scalaModules =
      if (sbv.startsWith("3"))
        Set(
          ModuleName("scala3-library"),
          ModuleName("scala3-compiler")
        )
      else
        Set(
          ModuleName("scala-library"),
          ModuleName("scala-compiler"),
          ModuleName("scala-reflect"),
          ModuleName("scalap")
        )

    dep =>
      if (dep.module.organization == scalaOrg && scalaModules.contains(dep.module.name))
        dep.copy(versionConstraint = sv)
      else
        dep
  }

  @deprecated("Use the override accepting a VersionConstraint instead", "2.1.25")
  def overrideScalaModule(
    sv: String,
    scalaOrg: Organization
  ): Dependency => Dependency =
    overrideScalaModule(
      VersionConstraint0(sv),
      scalaOrg
    )

  /** Replaces the full suffix _2.12.8 with the given Scala version.
    */
  def overrideFullSuffix(sv: String): Dependency => Dependency = {
    val sbv = sv.split('.').take(2).mkString(".")
    def fullCrossVersionBase(module: Module): Option[String] =
      if (module.attributes.isEmpty && !module.name.value.endsWith("_" + sv)) {
        val idx = module.name.value.lastIndexOf("_" + sbv + ".")
        if (idx < 0)
          None
        else {
          val lastPart = module.name.value.substring(idx + 1 + sbv.length + 1)
          if (lastPart.isEmpty || lastPart.exists(c => !"01234566789MRC-.".contains(c)))
            None
          else
            Some(module.name.value.substring(0, idx))
        }
      }
      else
        None

    dep =>
      fullCrossVersionBase(dep.module) match {
        case Some(base) =>
          dep.copy(module = dep.module.copy(name = ModuleName(base + "_" + sv)))
        case None =>
          dep
      }
  }

  @deprecated("Use overrideScalaModule and overrideFullSuffix instead", "2.0.17")
  def forceScalaVersion(sv: String): Dependency => Dependency =
    overrideScalaModule(VersionConstraint0(sv)) andThen overrideFullSuffix(sv)

  private def finalSelector(
    dep: Dependency,
    configsOpt: Option[Set[Configuration]],
    defaultConfig: Configuration,
    defaultAttributes: VariantSelector.AttributesBased
  ): Either[DependencyError, VariantSelector] = {
    def actualConfig(config: Configuration, configs: Set[Configuration]): Configuration =
      actualConfiguration(
        if (config.isEmpty) defaultConfig else config,
        configs
      )
    (dep.variantSelector, configsOpt) match {
      case (c: VariantSelector.ConfigurationBased, Some(configs)) =>
        val actualConfig0 = actualConfig(c.configuration, configs)
        Right {
          if (actualConfig0 == c.configuration)
            c
          else
            VariantSelector.ConfigurationBased(actualConfig0)
        }
      case (c: VariantSelector.ConfigurationBased, None) =>
        val c0 = if (c.isEmpty) VariantSelector.ConfigurationBased(defaultConfig) else c
        c0.equivalentAttributesSelector.map(defaultAttributes + _).toRight {
          new VariantError.CannotFindEquivalentVariants(
            dep.module,
            dep.versionConstraint,
            c0.configuration
          )
        }
      case (attr: VariantSelector.AttributesBased, Some(configs)) =>
        val config = attr.equivalentConfiguration.getOrElse(
          actualConfig(Configuration.empty, configs)
        )
        Right(VariantSelector.ConfigurationBased(config))
      case (attr: VariantSelector.AttributesBased, None) =>
        Right(defaultAttributes + attr)
    }
  }

  private def fallbackConfigIfNecessary(
    dep: Dependency,
    configsOpt: Option[Set[Configuration]],
    defaultConfiguration: Configuration,
    defaultAttributes: VariantSelector.AttributesBased
  ): Dependency = {
    val updatedSelector = finalSelector(
      dep,
      configsOpt,
      defaultConfiguration,
      defaultAttributes
    ).getOrElse {
      // FIXME Can't convert the attributes to a config, this should be an error
      dep.variantSelector
    }
    if (dep.variantSelector == updatedSelector) dep
    else dep.copy(variantSelector = updatedSelector)
  }

  private def withFinalProperties(project: Project): Project =
    project.copy(properties = projectProperties(project))

  def enableDependencyOverridesDefault: Boolean = true
}

/** State of a dependency resolution.
  *
  * Done if method `isDone` returns `true`.
  *
  * @param conflicts:
  *   conflicting dependencies
  * @param projectCache0:
  *   cache of known projects
  * @param errorCache:
  *   keeps track of the modules whose project definition could not be found
  * @param repositories:
  *   repositories after mirror substitution, in resolution order
  */
@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class Resolution(
  rootDependencies: Seq[Dependency] = Nil,
  dependencySet: DependencySet = DependencySet.empty,
  forceVersions0: Map[Module, VersionConstraint0] = Map.empty,
  conflicts: Set[Dependency] = Set.empty,
  projectCache0: Map[Resolution.ModuleVersionConstraint, (ArtifactSource, Project)] = Map.empty,
  errorCache: Map[Resolution.ModuleVersionConstraint, Seq[String]] = Map.empty,
  finalDependenciesCache: Map[Dependency, Seq[Dependency]] = Map.empty,
  filter: Option[Dependency => Boolean] = None,
  reconciliation0: Option[Module => ConstraintReconciliation] = None,
  osInfo: Activation.Os = Activation.Os.empty,
  jdkVersion0: Option[Version0] = None,
  userActivations: Option[Map[String, Boolean]] = None,
  mapDependencies: Option[Dependency => Dependency] = None,
  extraProperties: Seq[(String, String)] = Nil,
  forceProperties: Map[String, String] = Map.empty, // FIXME Make that a seq too?
  defaultConfiguration: Configuration = Configuration.defaultRuntime,
  @since
  keepProvidedDependencies: Boolean = false,
  @since
  forceDepMgmtVersions: Boolean = false,
  enableDependencyOverrides: Boolean = Resolution.enableDependencyOverridesDefault,
  @deprecated("Use boms instead", "2.1.18")
  bomDependencies: Seq[Dependency] = Nil,
  @since
  @deprecated("Use boms instead", "2.1.19")
  bomModuleVersions: Seq[(Module, String)] = Nil,
  @since
  boms: Seq[BomDependency] = Nil,
  @since
  defaultVariantAttributes: VariantSelector.AttributesBased =
    VariantSelector.AttributesBased.empty,
  @since
  ignoreOptionalFromDepMgmt: Boolean = false,
  @since
  repositories: Seq[Repository] = Nil
) {

  lazy val dependencies: Set[Dependency] =
    dependencySet.set

  override lazy val hashCode: Int = super.hashCode

  @deprecated("Use forceVersions0 instead", "2.1.25")
  def forceVersions: Map[Module, String] =
    forceVersions0.map {
      case (mod, ver) =>
        (mod, ver.asString)
    }
  @deprecated("Use withForceVersions0 instead", "2.1.25")
  def withForceVersions(newForceVersions: Map[Module, String]): Resolution =
    copy(
      forceVersions0 = newForceVersions.map {
        case (mod, ver) =>
          (mod, VersionConstraint0(ver))
      }
    )

  @deprecated("Use projectCache0 instead", "2.1.25")
  def projectCache: Map[(Module, String), (ArtifactSource, Project)] =
    projectCache0.map {
      case ((mod, ver), value) =>
        ((mod, ver.asString), value)
    }
  @deprecated("Use withProjectCache0 instead", "2.1.25")
  def withProjectCache(newProjectCache: Map[(Module, String), (ArtifactSource, Project)])
    : Resolution =
    copy(
      projectCache0 = newProjectCache.map {
        case ((mod, ver), value) =>
          ((mod, VersionConstraint0(ver)), value)
      }
    )

  @deprecated("Use reconciliation0 instead", "2.1.25")
  def reconciliation: Option[Module => Reconciliation] =
    reconciliation0.map { f => mod =>
      f(mod) match {
        case ConstraintReconciliation.Default => Reconciliation.Default
        case ConstraintReconciliation.Relaxed => Reconciliation.Relaxed
        case ConstraintReconciliation.Strict  => Reconciliation.Strict
        case ConstraintReconciliation.SemVer  => Reconciliation.SemVer
      }
    }
  @deprecated("Use withReconciliation0 instead", "2.1.25")
  def withReconciliation(newReconciliation: Option[Module => Reconciliation]): Resolution =
    copy(
      reconciliation0 = newReconciliation.map { f => mod =>
        ConstraintReconciliation(f(mod).id).getOrElse {
          sys.error("Cannot happen")
        }
      }
    )

  @deprecated("Use jdkVersion0 instead", "2.1.25")
  def jdkVersion: Option[String] =
    jdkVersion0.map(_.asString)
  @deprecated("Use withJdkVersion0 instead", "2.1.25")
  def withJdkVersion(newJdkVersion: Option[String]): Resolution =
    copy(jdkVersion0 = newJdkVersion.map(Version0(_)))

  def withDependencies(dependencies: Set[Dependency]): Resolution =
    copy(dependencySet = dependencySet.setValues(dependencies))

  def addToErrorCache0(entries: Iterable[(Resolution.ModuleVersionConstraint, Seq[String])])
    : Resolution =
    copyWithCache(
      errorCache = errorCache ++ entries
    )

  @deprecated("Use addToErrorCache0 instead", "2.1.25")
  def addToErrorCache(entries: Iterable[((Module, String), Seq[String])])
    : Resolution =
    addToErrorCache0(
      entries.map {
        case ((mod, ver), value) =>
          ((mod, VersionConstraint0(ver)), value)
      }
    )

  private def copyWithCache(
    rootDependencies: Seq[Dependency] = rootDependencies,
    dependencySet: DependencySet = dependencySet,
    conflicts: Set[Dependency] = conflicts,
    errorCache: Map[Resolution.ModuleVersionConstraint, Seq[String]] = errorCache
    // don't allow changing mapDependencies here - that would invalidate finalDependenciesCache
    // don't allow changing projectCache0 here - use addToProjectCache0 that takes forceProperties into account
  ): Resolution =
    copy(
      rootDependencies = rootDependencies,
      dependencySet = dependencySet,
      conflicts = conflicts,
      errorCache = errorCache,
      finalDependenciesCache =
        if (finalDependenciesCache0.isEmpty) finalDependenciesCache
        else finalDependenciesCache ++ finalDependenciesCache0.asScala
    )

  private def withExtraAndForceProperties(
    p: Project,
    hasExtraOrForceProps: Boolean,
    forcePropKeys: Set[String],
    forcePropVec: Vector[(String, String)]
  ): Project =
    if (!hasExtraOrForceProps) p
    else
      p.copy(
        properties = LazyProperties.merge(
          Seq(
            extraProperties,
            LazyProperties.filterKeysNotIn(p.properties, forcePropKeys),
            forcePropVec
          )
        )
      )

  def addToProjectCache0(
    projects: (Resolution.ModuleVersionConstraint, (ArtifactSource, Project))*
  ): Resolution = {

    val duplicates = projects
      .collect {
        case (modVer, _) if projectCache0.contains(modVer) =>
          modVer
      }

    assert(
      duplicates.isEmpty,
      s"Projects already added in resolution: ${duplicates.mkString(", ")}"
    )

    val hasExtraOrForceProps = extraProperties.nonEmpty || forceProperties.nonEmpty
    val forcePropKeys = if (forceProperties.nonEmpty) forceProperties.keySet else Set.empty[String]
    val forcePropVec  = if (forceProperties.nonEmpty) forceProperties.toVector else Vector.empty

    copy(
      finalDependenciesCache =
        if (finalDependenciesCache0.isEmpty) finalDependenciesCache
        else finalDependenciesCache ++ finalDependenciesCache0.asScala,
      projectCache0 =
        projectCache0 ++ projects.map {
          case (modVer, (s, p)) =>
            val pWithProps =
              withExtraAndForceProperties(p, hasExtraOrForceProps, forcePropKeys, forcePropVec)
            val p0 = withDependencyManagement(pWithProps)
            (modVer, (s, p0))
        }
    )
  }

  @deprecated("Use addToProjectCache0 instead", "2.1.25")
  def addToProjectCache(
    projects: ((Module, String), (ArtifactSource, Project))*
  ): Resolution =
    addToProjectCache0(
      projects.map {
        case ((mod, ver), value) =>
          ((mod, VersionConstraint0(ver)), value)
      }: _*
    )

  import Resolution._

  private[core] val finalDependenciesCache0 = new ConcurrentHashMap[Dependency, Seq[Dependency]]

  private def finalDependencies0(dep: Dependency): Either[DependencyError, Seq[Dependency]] =
    if (dep.transitive) {
      val cached0 = finalDependenciesCache0.get(dep)
      val deps =
        if (cached0 != null) cached0
        else if (finalDependenciesCache.isEmpty) null
        else
          finalDependenciesCache.get(dep) match {
            case Some(d) => d
            case None    => null
          }

      if (deps == null)
        projectCache0.get(dep.moduleVersionConstraint) match {
          case Some((_, proj)) =>
            val resOrError = finalDependencies(
              dep,
              proj,
              defaultConfiguration,
              defaultVariantAttributes,
              k => projectCache0.get(k).map(_._2),
              keepProvidedDependencies,
              forceDepMgmtVersions,
              ignoreOptionalFromDepMgmt,
              enableDependencyOverrides
            ).map(_.filter(filter getOrElse defaultFilter))
              .map(res0 => mapDependencies.fold(res0)(res0.map(_)))
            for (res <- resOrError)
              finalDependenciesCache0.put(dep, res)
            resOrError
          case None => Right(Nil)
        }
      else
        Right(deps)
    }
    else
      Right(Nil)

  def dependenciesOf0(dep: Dependency): Either[DependencyError, Seq[Dependency]] =
    dependenciesOf0(dep, withRetainedVersions = false)

  @deprecated("Use dependenciesOf0 instead", "2.1.25")
  def dependenciesOf(dep: Dependency): Seq[Dependency] =
    dependenciesOf0(dep).toTry.get

  def dependenciesOf0(
    dep: Dependency,
    withRetainedVersions: Boolean
  ): Either[DependencyError, Seq[Dependency]] =
    dependenciesOf0(
      dep,
      withRetainedVersions = withRetainedVersions,
      withReconciledVersions = false,
      withFallbackConfig = false
    )

  @deprecated("Use dependenciesOf0 instead", "2.1.25")
  def dependenciesOf(
    dep: Dependency,
    withRetainedVersions: Boolean
  ): Seq[Dependency] =
    dependenciesOf0(dep, withRetainedVersions).toTry.get

  private def configsOf(dep: Dependency): Option[Set[Configuration]] = {
    val reconciledVersion = reconciledVersions.getOrElse(
      dep.module,
      sys.error(s"No reconciled version found for ${dep.module}")
    )
    projectCache0
      .get((dep.module, reconciledVersion))
      .map(_._2)
      .map { proj =>
        if (proj.variants.isEmpty)
          Some(proj.configurations.keySet)
        else
          None
      }
      .getOrElse(Some(Set.empty))
  }

  private def updated(
    dep: Dependency,
    withRetainedVersions: Boolean,
    withReconciledVersions: Boolean,
    withFallbackConfig: Boolean,
    loose: Boolean = false
  ): Dependency = {
    var dep0 = dep
    if (withRetainedVersions)
      (if (loose) retainedVersionsLoose else retainedVersions).get(dep0.module) match {
        case Some(v) =>
          val newVer = VersionConstraint0.fromVersion(v)
          if (newVer != dep0.versionConstraint)
            dep0 = dep0.copy(versionConstraint = newVer)
        case None =>
      }
    else if (withReconciledVersions)
      reconciledVersions.get(dep0.module) match {
        case Some(newVer) if newVer != dep0.versionConstraint =>
          dep0 = dep0.copy(versionConstraint = newVer)
        case _ =>
      }
    if (withFallbackConfig)
      dep0 = Resolution.fallbackConfigIfNecessary(
        dep0,
        configsOf(dep0),
        defaultConfiguration,
        defaultVariantAttributes
      )
    dep0
  }

  def dependenciesOf0(
    dep: Dependency,
    withRetainedVersions: Boolean,
    withReconciledVersions: Boolean,
    withFallbackConfig: Boolean
  ): Either[DependencyError, Seq[Dependency]] =
    finalDependencies0(dep).map { deps =>
      if (withRetainedVersions || withFallbackConfig)
        deps.map(updated(_, withRetainedVersions, withReconciledVersions, withFallbackConfig))
      else
        deps
    }

  @deprecated("Use dependenciesOf0 instead", "2.1.25")
  def dependenciesOf(
    dep: Dependency,
    withRetainedVersions: Boolean,
    withReconciledVersions: Boolean,
    withFallbackConfig: Boolean
  ): Seq[Dependency] =
    dependenciesOf0(
      dep,
      withRetainedVersions,
      withReconciledVersions,
      withFallbackConfig
    ).toTry.get

  def dependenciesOf0(
    dep: Dependency,
    withRetainedVersions: Boolean,
    withFallbackConfig: Boolean
  ): Either[DependencyError, Seq[Dependency]] =
    dependenciesOf0(
      dep,
      withRetainedVersions,
      withReconciledVersions = !withRetainedVersions,
      withFallbackConfig
    )

  @deprecated("Use dependenciesOf0 instead", "2.1.25")
  def dependenciesOf(
    dep: Dependency,
    withRetainedVersions: Boolean,
    withFallbackConfig: Boolean
  ): Seq[Dependency] =
    dependenciesOf0(
      dep,
      withRetainedVersions,
      withFallbackConfig
    ).toTry.get

  /** Transitive dependencies of the current dependencies, according to what there currently is in
    * cache.
    *
    * No attempt is made to solve version conflicts here.
    */
  lazy val transitiveDependenciesAndErrors
    : (Seq[(Dependency, DependencyError)], Seq[Dependency]) = {
    val hasConflicts = conflicts.nonEmpty
    val errorsB      = Vector.newBuilder[(Dependency, DependencyError)]
    val depsB        = Vector.newBuilder[Dependency]
    val it           = dependencySet.minimizedSet.iterator
    while (it.hasNext) {
      val dep = it.next()
      if (!hasConflicts || !conflicts.contains(dep))
        finalDependencies0(dep) match {
          case Right(deps) => depsB ++= deps
          case Left(err)   => errorsB += ((dep, err))
        }
    }
    (errorsB.result(), depsB.result())
  }

  def transitiveDependencies: Seq[Dependency] = transitiveDependenciesAndErrors._2

  private lazy val globalBomModuleVersions =
    ResolutionInternals.deprecatedBomDependencies(this)
      .map(_.moduleVersionConstraint)
      .map { case (m, v) =>
        BomDependency(m, v, defaultConfiguration)
      } ++
      ResolutionInternals.deprecatedBomModuleVersions(this)
        .map { case (m, v) => BomDependency(m, VersionConstraint0(v), defaultConfiguration) } ++
      boms
  private lazy val allBomModuleVersions =
    globalBomModuleVersions ++ rootDependencies.flatMap(_.bomDependencies)
  private def bomEntries(bomDeps: Seq[BomDependency]): Overrides =
    Overrides.add(
      (for {
        bomDep          <- bomDeps
        (_, bomProject) <- projectCache0.get(bomDep.moduleVersionConstraint).toSeq
        bomConfig0 = actualConfiguration(
          if (bomDep.config.isEmpty) defaultConfiguration
          else bomDep.config,
          bomProject.configurations
        )
        // adding the initial config too in case it's the "provided" config
        keepConfigs = bomProject.allConfigurations.getOrElse(bomConfig0, Set()) + bomConfig0
      } yield {
        val retainedEntries = bomProject.overrides.filterByKeepVariant { variant =>
          variant match {
            case c: Variant.Configuration => keepConfigs.contains(c.configuration)
            case _: Variant.Attributes    => false
          }
        }
        withProperties(retainedEntries, new PropertiesWrapper(projectProperties(bomProject).toMap))
      }): _*
    )
  lazy val bomDepMgmtOverrides = bomEntries(globalBomModuleVersions)
  @deprecated("Use bomDepMgmtOverrides.flatten instead", "2.1.23")
  def bomDepMgmt = bomDepMgmtOverrides.flatten.toMap
  lazy val hasAllBoms =
    allBomModuleVersions.forall { bomDep =>
      projectCache0.contains(bomDep.moduleVersionConstraint)
    }
  lazy val processedRootDependencies =
    if (hasAllBoms) {
      val rootDependenciesWithDefaultConfig =
        rootDependencies.map { dep =>
          withNormalizedOptional(withDefaultConfig(dep, defaultConfiguration))
        }
      val rootDependencies0 =
        if (bomDepMgmtOverrides.isEmpty) rootDependenciesWithDefaultConfig
        else
          rootDependenciesWithDefaultConfig.map { rootDep =>
            val rootDep0 = rootDep.addOverrides(bomDepMgmtOverrides)
            if (rootDep0.versionConstraint.asString.isEmpty)
              bomDepMgmtOverrides.get(DependencyManagement.Key.from(rootDep0)) match {
                case Some(values) => rootDep0.copy(versionConstraint = values.versionConstraint)
                case None         => rootDep0
              }
            else
              rootDep0
          }
      rootDependencies0.map { rootDep =>
        val depBomDepMgmt = bomEntries(rootDep.bomDependencies)
        val overrideDepBomDepMgmt =
          bomEntries(rootDep.bomDependencies.filter(_.forceOverrideVersions))
        val rootDep0 = rootDep.addOverrides(depBomDepMgmt)
        val key      = DependencyManagement.Key.from(rootDep0)
        overrideDepBomDepMgmt.get(key) match {
          case Some(overrideValues) =>
            rootDep0.copy(versionConstraint = overrideValues.versionConstraint)
          case None =>
            if (rootDep0.versionConstraint.asString.isEmpty)
              depBomDepMgmt.get(key) match {
                case Some(values) => rootDep0.copy(versionConstraint = values.versionConstraint)
                case None         => rootDep0
              }
            else
              rootDep0
        }
      }
    }
    else
      Nil

  /** The "next" dependency set, made of the current dependencies and their transitive dependencies,
    * trying to solve version conflicts. Transitive dependencies are calculated with the current
    * cache.
    *
    * May contain dependencies added in previous iterations, but no more required. These are
    * filtered below, see `newDependencies`.
    *
    * Returns a tuple made of the conflicting dependencies, all the dependencies, and the retained
    * version of each module.
    */
  lazy val nextDependenciesAndConflicts
    : (Seq[Dependency], Seq[Dependency], Map[Module, VersionConstraint0]) =
    // TODO Provide the modules whose version was forced by dependency overrides too
    merge0(
      processedRootDependencies ++ transitiveDependencies,
      forceVersions0,
      reconciliation0
    )

  lazy val retainedVersions: Map[Module, Version0] =
    nextDependenciesAndConflicts._3.map {
      case k @ (m, v) =>
        projectCache0.get(k)
          .map {
            case (_, proj) =>
              m -> proj.actualVersion0
          }
          .getOrElse {
            sys.error(s"Cannot find $m:${v.asString} in projectCache")
          }
    }

  // same as retainedVersions, but doesn't throw if a module isn't found
  // useful for failed resolutions
  private[coursier] lazy val retainedVersionsLoose: Map[Module, Version0] =
    nextDependenciesAndConflicts._3.map {
      case k @ (m, v) =>
        val finalVersion = projectCache0.get(k)
          .map {
            case (_, proj) =>
              proj.actualVersion0
          }
          .getOrElse {
            Version0(v.generateString)
          }
        m -> finalVersion
    }

  def reconciledVersions: Map[Module, VersionConstraint0] =
    nextDependenciesAndConflicts._3

  /** The modules we miss some info about.
    */
  lazy val missingFromCache: Set[ModuleVersionConstraint] = {
    val b = Set.newBuilder[ModuleVersionConstraint]
    if (allBomModuleVersions.nonEmpty) {
      val bomIt = allBomModuleVersions.iterator
      while (bomIt.hasNext) {
        val mv = bomIt.next().moduleVersionConstraint
        if (!projectCache0.contains(mv) && !errorCache.contains(mv))
          b += mv
      }
    }

    // Every (module, versionConstraint) in nextDependenciesAndConflicts._2 is present in
    // nextDependenciesAndConflicts._3 (the reconciled map), which has one entry per unique module.
    val reconciled = nextDependenciesAndConflicts._3
    val recIt      = reconciled.iterator
    while (recIt.hasNext) {
      val mv = recIt.next()
      if (!projectCache0.contains(mv) && !errorCache.contains(mv))
        b += mv
    }

    // Every (module, versionConstraint) in dependencies is also present in dependencySet.minimizedSet.
    // Skip entries already checked via `reconciled` above.
    val depIt = dependencySet.minimizedSet.iterator
    while (depIt.hasNext) {
      val dep = depIt.next()
      val alreadyChecked = reconciled.get(dep.module) match {
        case Some(v) => v == dep.versionConstraint
        case None    => false
      }
      if (!alreadyChecked) {
        val mv = dep.moduleVersionConstraint
        if (!projectCache0.contains(mv) && !errorCache.contains(mv))
          b += mv
      }
    }

    b.result()
  }

  /** Whether the resolution is done.
    */
  lazy val isDone: Boolean = {
    def isFixPoint = {
      val (nextConflicts, _, _) = nextDependenciesAndConflicts
      val nextConflictsSet =
        if (nextConflicts.isEmpty) Set.empty[Dependency]
        else nextConflicts.toSet
      val nextDeps =
        if (nextConflictsSet.isEmpty) newDependencies
        else newDependencies ++ nextConflictsSet

      dependencies == nextDeps &&
      conflicts == nextConflictsSet
    }

    missingFromCache.isEmpty && isFixPoint
  }

  /** Returns a map giving the dependencies that brought each of the dependency of the "next"
    * dependency set.
    *
    * The versions of all the dependencies returned are erased (emptied).
    */
  lazy val reverseDependencies: Map[Dependency, Vector[Dependency]] = {
    val (updatedConflicts, updatedDeps, _) = nextDependenciesAndConflicts

    val knownDeps = (updatedDeps ++ updatedConflicts)
      .map(_.clearVersion)
      .toSet

    // Equivalent to grouping (trDep.clearVersion, dep.clearVersion) pairs by their first
    // element, then filtering keys with knownDeps, but in a single pass without
    // intermediate collections
    val grouped =
      new mutable.HashMap[Dependency, mutable.Builder[Dependency, Vector[Dependency]]]()
    for {
      dep   <- updatedDeps
      trDep <- finalDependencies0(dep).toOption.getOrElse(Nil)
      key = trDep.clearVersion
      if knownDeps(key)
    }
      grouped.getOrElseUpdate(key, Vector.newBuilder[Dependency]) += dep.clearVersion

    val b = Map.newBuilder[Dependency, Vector[Dependency]]
    for ((key, valuesBuilder) <- grouped)
      b += key -> valuesBuilder.result()
    b.result()
  }

  /** Returns dependencies from the "next" dependency set, filtering out those that are no more
    * required.
    *
    * The versions of all the dependencies returned are erased (emptied).
    */
  lazy val remainingDependencies: Set[Dependency] = {
    val (updatedConflicts, updatedDeps, _) = nextDependenciesAndConflicts

    val knownDeps = new java.util.HashSet[Dependency](
      (updatedDeps.size + updatedConflicts.size) * 2
    )
    val uIt = updatedDeps.iterator
    while (uIt.hasNext)
      knownDeps.add(uIt.next().clearVersion)
    val cIt = updatedConflicts.iterator
    while (cIt.hasNext)
      knownDeps.add(cIt.next().clearVersion)

    val res = Set.newBuilder[Dependency]
    val rIt = processedRootDependencies.iterator
    while (rIt.hasNext)
      res += rIt.next().clearVersion

    val seenDeps = new java.util.HashSet[Dependency](updatedDeps.size * 2)
    val dIt      = updatedDeps.iterator
    while (dIt.hasNext) {
      val dep = dIt.next()
      if (seenDeps.add(dep))
        finalDependencies0(dep) match {
          case Right(trDeps) =>
            val tIt = trDeps.iterator
            while (tIt.hasNext) {
              val key = tIt.next().clearVersion
              if (knownDeps.contains(key))
                res += key
            }
          case Left(_) =>
        }
    }

    res.result()
  }

  /** The final next dependency set, stripped of no more required ones.
    */
  lazy val newDependencies: Set[Dependency] = {
    val (_, updatedDeps, _) = nextDependenciesAndConflicts
    if (updatedDeps.isEmpty) Set.empty
    else {
      val updatedSet = {
        val b  = Set.newBuilder[Dependency]
        val it = updatedDeps.iterator
        while (it.hasNext)
          b += it.next()
        b.result()
      }

      // Every dependency in `updatedDeps` came either from `processedRootDependencies` or from
      // `finalDependencies0(d)` for some `d` in `dependencySet.minimizedSet -- conflicts`.
      // If every such `d` is still present unchanged in `updatedSet`, then every element of
      // `updatedSet` is guaranteed to remain required, avoiding a full `remainingDependencies` pass.
      val hasConflicts = conflicts.nonEmpty
      var allRetained  = true
      val minIt        = dependencySet.minimizedSet.iterator
      while (allRetained && minIt.hasNext) {
        val d = minIt.next()
        if ((!hasConflicts || !conflicts.contains(d)) && !updatedSet.contains(d))
          allRetained = false
      }

      if (allRetained) updatedSet
      else {
        val brought = new java.util.HashSet[Dependency](updatedSet.size * 2)
        val rIt     = processedRootDependencies.iterator
        while (rIt.hasNext)
          brought.add(rIt.next().clearVersion)

        val uIt = updatedSet.iterator
        while (uIt.hasNext)
          finalDependencies0(uIt.next()) match {
            case Right(trDeps) =>
              val tIt = trDeps.iterator
              while (tIt.hasNext)
                brought.add(tIt.next().clearVersion)
            case Left(_) =>
          }

        val b   = Set.newBuilder[Dependency]
        val fIt = updatedSet.iterator
        while (fIt.hasNext) {
          val dep = fIt.next()
          if (brought.contains(dep.clearVersion))
            b += dep
        }
        b.result()
      }
    }
  }

  // Lazy val here was a performance issue
  private def nextNoMissingUnsafe: Resolution = {
    val (newConflicts, _, _) = nextDependenciesAndConflicts
    val newConflictsSet =
      if (newConflicts.isEmpty) Set.empty[Dependency]
      else newConflicts.toSet
    val nextDeps =
      if (newConflictsSet.isEmpty) newDependencies
      else newDependencies ++ newConflictsSet
    val nextDepSet =
      if (nextDeps == dependencySet.set) dependencySet
      else dependencySet.setValues(nextDeps)

    if (
      (nextDepSet eq dependencySet) && newConflictsSet == conflicts && finalDependenciesCache0.isEmpty
    )
      this
    else
      copyWithCache(
        dependencySet = nextDepSet,
        conflicts = newConflictsSet
      )
  }

  @tailrec
  private[core] final def nextIfNoMissingWithDone: (Resolution, Boolean) = {
    val missing = missingFromCache

    if (missing.isEmpty) {
      val next0 = nextNoMissingUnsafe

      if (next0.dependencySet == dependencySet && next0.conflicts == conflicts)
        (next0, true)
      else
        next0.nextIfNoMissingWithDone
    }
    else
      (this, false)
  }

  /** If no module info is missing, the next state of the resolution, which can be immediately
    * calculated. Else, the current resolution.
    */
  final def nextIfNoMissing: Resolution =
    nextIfNoMissingWithDone._1

  /** Required modules for the dependency management of `project`.
    */
  def dependencyManagementRequirements0(
    project: Project
  ): Set[ModuleVersionConstraint] =
    dependencyManagementRequirementsWithLookup(
      project,
      k => projectCache0.get(k).map(_._2)
    )

  private def dependencyManagementRequirementsWithLookup(
    project: Project,
    projectLookup: ModuleVersionConstraint => Option[Project]
  ): Set[ModuleVersionConstraint] = {

    val needsParent =
      project.parent0.exists {
        par0 =>
          val parentFound = projectLookup(par0).isDefined || errorCache.contains(par0)
          !parentFound
      }

    if (needsParent)
      project.parent0.toSet
    else {
      val hasDirectImportCandidate =
        project.dependencies0.exists(vd => mightBeImport(vd._1, vd._2)) ||
        project.dependencyManagement0.exists(vd => mightBeImport(vd._1, vd._2))

      if (!hasDirectImportCandidate && project.profiles.isEmpty)
        Set.empty
      else {
        val parentProperties0 = LazyProperties.merge(
          parents(project, projectLookup)
            .map(_.properties)
        )

        val profiles =
          if (project.profiles.isEmpty) Nil
          else {
            // 1.1 (see above)
            val approxProperties =
              LazyProperties.merge(parentProperties0, projectProperties(project))
            profiles0(
              project,
              approxProperties.toMap,
              osInfo,
              jdkVersion0,
              userActivations
            )
          }

        val hasProfileImportCandidate =
          profiles.exists { p =>
            p.dependencies.exists(cd => mightBeImportConfig(cd._1)) ||
            p.dependencyManagement.exists(cd => mightBeImportConfig(cd._1))
          }

        if (!hasDirectImportCandidate && !hasProfileImportCandidate)
          Set.empty
        else {
          val profileProperties =
            if (profiles.isEmpty) Nil
            else LazyProperties.mergeLayerMaps(profiles.map(_.properties))

          val projectProps =
            if (profileProperties.isEmpty) project.properties
            else LazyProperties.merge(project.properties, profileProperties)

          val propertiesMap0 = LazyProperties.merge(
            LazyProperties.merge(parentProperties0, projectProps),
            staticProjectPropertiesLayer(project)
          )
          val propertiesWrapper0 = new PropertiesWrapper(propertiesMap0.toMap)

          val b = Set.newBuilder[ModuleVersionConstraint]
          def collectFrom(seq: Seq[(Variant, Dependency)]): Unit = {
            val it = seq.iterator
            while (it.hasNext) {
              val vd = it.next()
              if (mightBeImport(vd._1, vd._2)) {
                val (v0, dep0) = withProperties(vd, propertiesWrapper0)
                if (isImport(v0, dep0))
                  b += dep0.moduleVersionConstraint
              }
            }
          }
          def collectFromConfigs(seq: Seq[(Configuration, Dependency)]): Unit = {
            val it = seq.iterator
            while (it.hasNext) {
              val (c, d) = it.next()
              if (mightBeImportConfig(c)) {
                val (v0, dep0) = withProperties((Variant.Configuration(c), d), propertiesWrapper0)
                if (isImport(v0, dep0))
                  b += dep0.moduleVersionConstraint
              }
            }
          }

          collectFrom(project.dependencies0)
          collectFrom(project.dependencyManagement0)
          if (hasProfileImportCandidate) {
            val pIt = profiles.iterator
            while (pIt.hasNext) {
              val p = pIt.next()
              collectFromConfigs(p.dependencies)
              collectFromConfigs(p.dependencyManagement)
            }
          }

          b.result()
        }
      }
    }
  }

  /** Discover additional missing dependency-management modules for pending projects whose parent
    * chain is already fetched (in `projectCache0`, `pending`, or `errorCache`) — since imported
    * BOMs never contribute properties — as well as property-free top-level imports of pending
    * projects whose parent is still unfetched. This lets `ResolutionProcess` fetch them in the
    * current round instead of waiting for parent BOMs to finish first.
    */
  private[core] def lookaheadDepMgmtMissing(
    remainingSuccesses: Seq[(ModuleVersionConstraint, (ArtifactSource, Project))],
    remainingModVers: Set[ModuleVersionConstraint]
  ): Set[ModuleVersionConstraint] = {
    val extra = Set.newBuilder[ModuleVersionConstraint]

    def addIfMissing(mv: ModuleVersionConstraint): Unit =
      if (
        !projectCache0.contains(mv) &&
        !errorCache.contains(mv) &&
        !remainingModVers.contains(mv)
      )
        extra += mv

    def collectLiteralImports(seq: Seq[(Variant, Dependency)]): Unit = {
      val it = seq.iterator
      while (it.hasNext) {
        val (v, dep) = it.next()
        if (isImport(v, dep) && !dep.module.hasProperties) {
          val vStr = dep.versionConstraint.asString
          if (vStr.nonEmpty && vStr.indexOf("${") < 0 && vStr == vStr.trim)
            addIfMissing(dep.moduleVersionConstraint)
        }
      }
    }

    var pendingParentCandidates: mutable.ArrayBuffer[(Project, ModuleVersionConstraint)] = null
    val scanIt = remainingSuccesses.iterator
    while (scanIt.hasNext) {
      val (_, (_, rawProj)) = scanIt.next()
      rawProj.parent0 match {
        case Some(par) if !projectCache0.contains(par) && !errorCache.contains(par) =>
          val hasDirectImportCandidate =
            rawProj.dependencies0.exists(vd => mightBeImport(vd._1, vd._2)) ||
            rawProj.dependencyManagement0.exists(vd => mightBeImport(vd._1, vd._2))
          if (remainingModVers.contains(par)) {
            if (hasDirectImportCandidate || rawProj.profiles.nonEmpty) {
              if (pendingParentCandidates == null)
                pendingParentCandidates =
                  new mutable.ArrayBuffer[(Project, ModuleVersionConstraint)](4)
              pendingParentCandidates += ((rawProj, par))
            }
          }
          else if (hasDirectImportCandidate) {
            collectLiteralImports(rawProj.dependencies0)
            collectLiteralImports(rawProj.dependencyManagement0)
          }
        case _ =>
      }
    }

    if (pendingParentCandidates != null) {
      val pendingMap = new java.util.HashMap[ModuleVersionConstraint, Project](
        remainingSuccesses.size * 2
      )
      val sIt = remainingSuccesses.iterator
      while (sIt.hasNext) {
        val (k, (_, p)) = sIt.next()
        pendingMap.put(k, p)
      }

      val hasExtraOrForceProps = extraProperties.nonEmpty || forceProperties.nonEmpty
      val forcePropKeys =
        if (forceProperties.nonEmpty) forceProperties.keySet else Set.empty[String]
      val forcePropVec = if (forceProperties.nonEmpty) forceProperties.toVector else Vector.empty

      val effectiveCache = new java.util.HashMap[ModuleVersionConstraint, Option[Project]]()
      val visiting       = new java.util.HashSet[ModuleVersionConstraint]()

      def effectiveProject(k: ModuleVersionConstraint): Option[Project] =
        projectCache0.get(k) match {
          case Some((_, p)) => Some(p)
          case None =>
            val cached = effectiveCache.get(k)
            if (cached != null) cached
            else {
              val raw = pendingMap.get(k)
              if (raw == null || !visiting.add(k)) None
              else {
                val resOpt: Option[Project] = raw.parent0 match {
                  case Some(par) if !errorCache.contains(par) && effectiveProject(par).isEmpty =>
                    None
                  case _ =>
                    val pWithProps = withExtraAndForceProperties(
                      raw,
                      hasExtraOrForceProps,
                      forcePropKeys,
                      forcePropVec
                    )
                    val parentProps0 = LazyProperties.merge(
                      parents(pWithProps, effectiveProject).map(_.properties)
                    )
                    val profiles =
                      if (pWithProps.profiles.isEmpty) Nil
                      else {
                        val approxProperties =
                          LazyProperties.merge(parentProps0, projectProperties(pWithProps))
                        profiles0(
                          pWithProps,
                          approxProperties.toMap,
                          osInfo,
                          jdkVersion0,
                          userActivations
                        )
                      }
                    val profileProperties =
                      if (profiles.isEmpty) Nil
                      else LazyProperties.mergeLayerMaps(profiles.map(_.properties))
                    val ownProps =
                      if (profileProperties.isEmpty) pWithProps.properties
                      else LazyProperties.merge(pWithProps.properties, profileProperties)
                    val retainedParentProps =
                      pWithProps.parent0.flatMap(effectiveProject).map(_.properties)
                    val effectiveProps = retainedParentProps match {
                      case None     => ownProps
                      case Some(pp) => LazyProperties.merge(pp, ownProps)
                    }
                    Some(pWithProps.copy(properties = effectiveProps))
                }
                visiting.remove(k)
                effectiveCache.put(k, resOpt)
                resOpt
              }
            }
        }

      var idx = 0
      while (idx < pendingParentCandidates.length) {
        val (rawProj, par) = pendingParentCandidates(idx)
        if (effectiveProject(par).isDefined) {
          val pWithProps = withExtraAndForceProperties(
            rawProj,
            hasExtraOrForceProps,
            forcePropKeys,
            forcePropVec
          )
          val reqs = dependencyManagementRequirementsWithLookup(pWithProps, effectiveProject)
          val rIt  = reqs.iterator
          while (rIt.hasNext)
            addIfMissing(rIt.next())
        }
        else {
          collectLiteralImports(rawProj.dependencies0)
          collectLiteralImports(rawProj.dependencyManagement0)
        }
        idx += 1
      }
    }

    extra.result()
  }

  private def mightBeImportConfig(config: Configuration): Boolean =
    config == Configuration.`import` || config.value.indexOf("${") >= 0

  private def mightBeImport(variant: Variant, dep: Dependency): Boolean =
    variant match {
      case v: Variant.Configuration =>
        mightBeImportConfig(v.configuration)
      case _: Variant.Attributes =>
        dep.variantSelector match {
          case _: VariantSelector.ConfigurationBased => false
          case attr: VariantSelector.AttributesBased =>
            attr.equivalentConfiguration.exists(_ == Configuration.`import`)
        }
    }

  private def isImport(variant: Variant, dep: Dependency): Boolean =
    variant match {
      case v: Variant.Configuration =>
        v.configuration == Configuration.`import`
      case _: Variant.Attributes =>
        dep.variantSelector match {
          case _: VariantSelector.ConfigurationBased => false
          case attr: VariantSelector.AttributesBased =>
            attr.equivalentConfiguration.exists(_ == Configuration.`import`)
        }
    }

  @deprecated("Use dependencyManagementRequirements0 instead", "2.1.25")
  def dependencyManagementRequirements(
    project: Project
  ): Set[(Module, String)] =
    dependencyManagementRequirements0(project).map {
      case (mod, ver) =>
        (mod, ver.asString)
    }

  /** Missing modules in cache, to get the full list of dependencies of `project`, taking dependency
    * management / inheritance into account.
    *
    * Note that adding the missing modules to the cache may unveil other missing modules, so these
    * modules should be added to the cache, and `dependencyManagementMissing0` checked again for new
    * missing modules.
    */
  def dependencyManagementMissing0(project: Project): Set[ModuleVersionConstraint] =
    dependencyManagementMissingWithCache(project, null)

  private[core] def dependencyManagementMissingWithCache(
    project: Project,
    knownComplete: mutable.HashSet[ModuleVersionConstraint]
  ): Set[ModuleVersionConstraint] = {
    val selfKey = (project.module, VersionConstraint0.fromVersion(project.version0))
    var hitSelf = false

    @tailrec
    def helper(
      toCheck: Set[ModuleVersionConstraint],
      done: Set[ModuleVersionConstraint],
      missing: Set[ModuleVersionConstraint]
    ): (Set[ModuleVersionConstraint], Set[ModuleVersionConstraint]) =
      if (toCheck.isEmpty)
        (missing, done)
      else if (toCheck.exists(done))
        helper(toCheck -- done, done, missing)
      else if (toCheck.exists(missing))
        helper(toCheck -- missing, done, missing)
      else if (knownComplete != null && toCheck.exists(knownComplete.contains))
        helper(toCheck.filterNot(knownComplete.contains), done, missing)
      else if (toCheck.exists(projectCache0.contains)) {
        val (checking, remaining) = toCheck.partition(projectCache0.contains)
        val directRequirements = checking.flatMap { mod =>
          val reqs = dependencyManagementRequirements0(projectCache0(mod)._2)
          if (!hitSelf && reqs.contains(selfKey)) hitSelf = true
          reqs
        }

        helper(remaining ++ directRequirements, done ++ checking, missing)
      }
      else if (toCheck.exists(errorCache.contains)) {
        val (errored, remaining) = toCheck.partition(errorCache.contains)
        helper(remaining, done ++ errored, missing)
      }
      else
        helper(Set.empty, done, missing ++ toCheck)

    val (missing, done) = helper(
      dependencyManagementRequirements0(project),
      Set(selfKey),
      Set.empty
    )

    if (knownComplete != null && missing.isEmpty && !hitSelf) {
      val it = done.iterator
      while (it.hasNext) {
        val k = it.next()
        if (k != selfKey && projectCache0.contains(k))
          knownComplete += k
      }
    }

    missing
  }

  @deprecated("Use dependencyManagementMissing0 instead", "2.1.25")
  def dependencyManagementMissing(project: Project): Set[(Module, String)] =
    dependencyManagementMissing0(project).map {
      case (mod, ver) =>
        (mod, ver.asString)
    }

  /** Add dependency management / inheritance related items to `project`, from what's available in
    * cache.
    *
    * It is recommended to have fetched what `dependencyManagementMissing0` returned prior to
    * calling this.
    */
  def withDependencyManagement(project: Project): Project = {

    /*

       Loosely following what [Maven says](http://maven.apache.org/components/ref/3.3.9/maven-model-builder/):
       (thanks to @MasseGuillaume for pointing that doc out)

    phase 1
         1.1 profile activation: see available activators. Notice that model interpolation hasn't happened yet, then interpolation for file-based activation is limited to ${basedir} (since Maven 3), System properties and request properties
         1.2 raw model validation: ModelValidator (javadoc), with its DefaultModelValidator implementation (source)
         1.3 model normalization - merge duplicates: ModelNormalizer (javadoc), with its DefaultModelNormalizer implementation (source)
         1.4 profile injection: ProfileInjector (javadoc), with its DefaultProfileInjector implementation (source)
         1.5 parent resolution until super-pom
         1.6 inheritance assembly: InheritanceAssembler (javadoc), with its DefaultInheritanceAssembler implementation (source). Notice that project.url, project.scm.connection, project.scm.developerConnection, project.scm.url and project.distributionManagement.site.url have a special treatment: if not overridden in child, the default value is parent's one with child artifact id appended
         1.7 model interpolation (see below)
     N/A     url normalization: UrlNormalizer (javadoc), with its DefaultUrlNormalizer implementation (source)
    phase 2, with optional plugin processing
     N/A     model path translation: ModelPathTranslator (javadoc), with its DefaultModelPathTranslator implementation (source)
     N/A     plugin management injection: PluginManagementInjector (javadoc), with its DefaultPluginManagementInjector implementation (source)
     N/A     (optional) lifecycle bindings injection: LifecycleBindingsInjector (javadoc), with its DefaultLifecycleBindingsInjector implementation (source)
         2.1 dependency management import (for dependencies of type pom in the <dependencyManagement> section)
         2.2 dependency management injection: DependencyManagementInjector (javadoc), with its DefaultDependencyManagementInjector implementation (source)
         2.3 model normalization - inject default values: ModelNormalizer (javadoc), with its DefaultModelNormalizer implementation (source)
     N/A     (optional) reports configuration: ReportConfigurationExpander (javadoc), with its DefaultReportConfigurationExpander implementation (source)
     N/A     (optional) reports conversion to decoupled site plugin: ReportingConverter (javadoc), with its DefaultReportingConverter implementation (source)
     N/A     (optional) plugins configuration: PluginConfigurationExpander (javadoc), with its DefaultPluginConfigurationExpander implementation (source)
         2.4 effective model validation: ModelValidator (javadoc), with its DefaultModelValidator implementation (source)

    N/A: does not apply here (related to plugins, path of project being built, ...)

     */

    // A bit fragile, but seems to work

    lazy val parentProperties0 = LazyProperties.merge(
      parents(project, k => projectCache0.get(k).map(_._2))
        .map(_.properties)
    )

    val profiles =
      if (project.profiles.isEmpty) Nil
      else {
        // 1.1 (see above)
        val approxProperties = LazyProperties.merge(parentProperties0, projectProperties(project))
        profiles0(
          project,
          approxProperties.toMap,
          osInfo,
          jdkVersion0,
          userActivations
        )
      }

    // 1.2 made from Pom.scala (TODO look at the very details?)

    // 1.3 & 1.4 (if only vaguely so)
    val profileProperties =
      if (profiles.isEmpty) Nil
      else
        LazyProperties.mergeLayerMaps(
          profiles.map(_.properties)
        )

    val project0 =
      if (profileProperties.isEmpty) project
      else
        project.copy(
          properties = LazyProperties.merge(project.properties, profileProperties)
        ) // belongs to 1.5 & 1.6

    lazy val propertiesWrapper0 = {
      val propertiesMap0 = LazyProperties.merge(
        LazyProperties.merge(parentProperties0, project0.properties),
        staticProjectPropertiesLayer(project)
      )
      new PropertiesWrapper(propertiesMap0.toMap)
    }

    val (importDeps, standardDeps) = {
      val dependencies0 =
        if (profiles.isEmpty) project0.dependencies0
        else
          addDependencies(
            project0.dependencies0 +:
              profiles.map(_.dependencies.map { case (c, d) => (Variant.Configuration(c), d) })
          )

      if (!dependencies0.exists(vd => mightBeImport(vd._1, vd._2)))
        (Nil, dependencies0)
      else {
        val importBuf   = mutable.ListBuffer.empty[Dependency]
        val standardBuf = mutable.ListBuffer.empty[(Variant, Dependency)]
        val it          = dependencies0.iterator
        while (it.hasNext) {
          val dep = it.next()
          if (mightBeImport(dep._1, dep._2)) {
            val (v0, dep0) = withProperties(dep, propertiesWrapper0)
            if (isImport(v0, dep0))
              importBuf += dep0
            else
              standardBuf += dep // not dep0 (properties will be substituted later)
          }
          else
            standardBuf += dep
        }
        (importBuf.toList, standardBuf.toList)
      }
    }

    val importDepsMgmt = {
      val dependenciesMgmt0 =
        if (profiles.isEmpty) project0.dependencyManagement0
        else
          addDependencies(
            project0.dependencyManagement0 +:
              profiles.map { profile =>
                profile.dependencyManagement.map {
                  case (c, d) =>
                    (Variant.Configuration(c), d)
                }
              }
          )

      if (!dependenciesMgmt0.exists(vd => mightBeImport(vd._1, vd._2)))
        Nil
      else {
        val importBuf = mutable.ListBuffer.empty[Dependency]
        val it        = dependenciesMgmt0.iterator
        while (it.hasNext) {
          val dep = it.next()
          if (mightBeImport(dep._1, dep._2)) {
            val (conf0, dep0) = withProperties(dep, propertiesWrapper0)
            if (isImport(conf0, dep0))
              importBuf += dep0
          }
        }
        importBuf.toList
      }
    }

    val parentDeps = project0.parent0.toSeq // belongs to 1.5 & 1.6

    val allImportDeps = (importDeps ++ importDepsMgmt)
      .map(dep => (dep.module, dep.versionConstraint, dep.endorseStrictVersions))

    val retainedParentDeps = parentDeps.filter(projectCache0.contains)
    val retainedImportDeps = allImportDeps.filter {
      case (mod, ver, _) =>
        projectCache0.contains((mod, ver))
    }

    val retainedParentProjects = retainedParentDeps.map(projectCache0(_)._2)
    val retainedImportProjects = retainedImportDeps.map {
      case (mod, ver, endorseStrictVersions) =>
        (projectCache0((mod, ver))._2, endorseStrictVersions)
    }

    val depMgmtInputs = {
      val ownInput =
        if (project0.dependencyManagement0.isEmpty) Nil
        else {
          val b  = mutable.ListBuffer.empty[(Configuration, Dependency)]
          val it = project0.dependencyManagement0.iterator
          while (it.hasNext) {
            val (variant, dep) = it.next()
            if (!isImport(variant, dep)) {
              val config = variant match {
                case c: Variant.Configuration =>
                  c.configuration
                case attr: Variant.Attributes =>
                  project0.depMgmtEquivalentConfigurations.getOrElse(attr, Configuration.empty)
              }
              b += (config -> dep)
            }
          }
          b.toList
        }
      val profileInputs =
        if (profiles.isEmpty) Nil
        else
          profiles.map { profile =>
            profile
              .dependencyManagement
              .filter(_._1 != Configuration.`import`)
          }
      (ownInput +: profileInputs)
        .filter(_.nonEmpty)
        .map { input =>
          Overrides(
            DependencyManagement.addDependencies(
              Map.empty,
              input,
              composeValues = enableDependencyOverrides
            )
          )
        }
    }

    val depMgmt = Overrides.add(
      // our dep management
      // takes precedence over dep imports
      // that takes precedence over parents
      depMgmtInputs ++
        retainedImportProjects.map {
          case (p, endorseStrictVersions) =>
            val overrides =
              withProperties(p.overrides, new PropertiesWrapper(projectProperties(p).toMap))
            if (endorseStrictVersions) overrides.enforceGlobalStrictVersions
            else overrides
        } ++
        retainedParentProjects.map { p =>
          withProperties(p.overrides, new PropertiesWrapper(staticProjectProperties(p).toMap))
        }: _*
    )

    val parentDependencies =
      if (retainedParentProjects.isEmpty) Nil
      else retainedParentProjects.flatMap(_.dependencies0)

    project0
      .copy(
        // Module.hasProperties is a cached lazy val on an interned instance, so this
        // is a field read for the vast majority of projects, whose artifactId holds no
        // property at all
        module =
          if (project0.module.hasProperties) {
            val name0 = project0.module.name.map(propertiesWrapper0.substitution)
            if (name0 == project0.module.name) project0.module
            else project0.module.copy(name = name0)
          }
          else project0.module,
        packagingOpt = project0.packagingOpt match {
          case Some(p) if p.value.indexOf("${") >= 0 =>
            Some(p.map(propertiesWrapper0.substitution))
          case other => other
        },
        version0 =
          if (project0.version0.asString.indexOf("${") >= 0)
            Version0(propertiesWrapper0.substitution.apply(project0.version0.asString))
          else project0.version0,
        dependencies0 =
          if (parentDependencies.isEmpty) standardDeps
          else standardDeps ++ parentDependencies,
        dependencyManagement0 = Nil,
        overrides = depMgmt,
        properties =
          if (retainedParentProjects.isEmpty) project0.properties
          else
            LazyProperties.merge(
              retainedParentProjects.map(_.properties) :+ project0.properties
            )
      )
  }

  /** Minimized dependency set. Returns `dependencies` with no redundancy.
    *
    * E.g. `dependencies` may contains several dependencies towards module org:name:version, a first
    * one excluding A and B, and a second one excluding A and C. In practice, B and C will be
    * brought anyway, because the first dependency doesn't exclude C, and the second one doesn't
    * exclude B. So having both dependencies is equivalent to having only one dependency towards
    * org:name:version, excluding just A.
    *
    * The same kind of substitution / filtering out can be applied with configurations. If
    * `dependencies` contains several dependencies towards org:name:version, a first one bringing
    * its configuration "runtime", a second one "compile", and the configuration mapping of
    * org:name:version says that "runtime" extends "compile", then all the dependencies brought by
    * the latter will be brought anyway by the former, so that the latter can be removed.
    *
    * @return
    *   A minimized `dependencies`, applying this kind of substitutions.
    */
  def minDependencies: Set[Dependency] =
    minimizedDependencies(
      withRetainedVersions = true,
      withReconciledVersions = false,
      withFallbackConfig = true
    )

  def minimizedDependencies(
    withRetainedVersions: Boolean = true,
    withReconciledVersions: Boolean = false,
    withFallbackConfig: Boolean = true
  ): Set[Dependency] =
    dependencySet.minimizedSet.map { dep =>
      updated(
        dep,
        withRetainedVersions = withRetainedVersions,
        withReconciledVersions = withReconciledVersions,
        withFallbackConfig = withFallbackConfig
      )
    }

  /** Same as minimizedDependencies, but doesn't throw upon internal inconsistency
    *
    * Such inconsistencies can happen with failed resolutions in particular.
    *
    * @param withRetainedVersions
    * @param withReconciledVersions
    * @param withFallbackConfig
    * @return
    */
  def minimizedDependenciesLoose(
    withRetainedVersions: Boolean = true,
    withReconciledVersions: Boolean = false,
    withFallbackConfig: Boolean = true
  ): Set[Dependency] =
    dependencySet.minimizedSet.map { dep =>
      updated(
        dep,
        withRetainedVersions = withRetainedVersions,
        withReconciledVersions = withReconciledVersions,
        withFallbackConfig = withFallbackConfig,
        loose = true
      )
    }

  private def orderedDependencies0(
    keepOverrides: Boolean,
    keepReconciledVersions: Boolean
  ): Seq[Dependency] = {
    val (_, updatedRootDependencies, _) = merge0(
      processedRootDependencies,
      forceVersions0,
      reconciliation0,
      preserveOrder = true
    )

    val queue  = new java.util.ArrayDeque[Dependency](updatedRootDependencies.size)
    val rootIt = updatedRootDependencies.iterator
    while (rootIt.hasNext) {
      val dep0 = withDefaultConfig(rootIt.next(), defaultConfiguration)
      queue.addLast(
        updated(
          dep0,
          withRetainedVersions = false,
          withReconciledVersions = true,
          withFallbackConfig = false
        )
      )
    }

    val seenRaw             = new java.util.HashSet[Dependency]
    var done                = DependencySet.empty
    val res                 = Vector.newBuilder[Dependency]
    val emptyConfigSelector = VariantSelector.ConfigurationBased(Configuration.empty)

    while (!queue.isEmpty) {
      val rawH  = queue.pollFirst()
      val rawH0 = if (keepOverrides) rawH else rawH.clearOverrides
      if (seenRaw.add(rawH0)) {
        val h0 = Resolution.fallbackConfigIfNecessary(
          rawH0,
          configsOf(rawH0),
          defaultConfiguration,
          defaultVariantAttributes
        )
        if (!done.covers(h0)) {
          done = done.add(h0)
          res += updated(
            h0,
            withRetainedVersions = !keepReconciledVersions,
            withReconciledVersions = keepReconciledVersions,
            withFallbackConfig = false
          )

          // Query finalDependencies0 with rawH (before fallback config resolution) when possible
          // so we hit finalDependenciesCache populated during resolution, avoiding recomputation.
          val lookupDep =
            if (
              h0.variantSelector == rawH0.variantSelector ||
              (h0.variantSelector != emptyConfigSelector &&
              (finalDependenciesCache.contains(rawH) || finalDependenciesCache0.containsKey(rawH)))
            )
              rawH
            else {
              val h = if (keepOverrides) h0 else rawH.copy(variantSelector = h0.variantSelector)
              if (
                h0.variantSelector == emptyConfigSelector ||
                finalDependenciesCache.contains(h)
              )
                h
              else
                rawH
            }

          finalDependencies0(lookupDep) match {
            case Right(children) if children.nonEmpty =>
              val childIt = children.iterator
              while (childIt.hasNext)
                queue.addLast(
                  updated(
                    childIt.next(),
                    withRetainedVersions = false,
                    withReconciledVersions = true,
                    withFallbackConfig = false
                  )
                )
            case _ =>
          }
        }
      }
    }

    res.result()
  }

  def orderedDependencies: Seq[Dependency] =
    orderedDependencies(keepReconciledVersions = false)
  def orderedDependenciesWithOverrides: Seq[Dependency] =
    orderedDependenciesWithOverrides(keepReconciledVersions = false)

  def orderedDependencies(keepReconciledVersions: Boolean): Seq[Dependency] =
    orderedDependencies0(keepOverrides = false, keepReconciledVersions = keepReconciledVersions)
  def orderedDependenciesWithOverrides(keepReconciledVersions: Boolean): Seq[Dependency] =
    orderedDependencies0(keepOverrides = true, keepReconciledVersions = keepReconciledVersions)

  def artifacts(): Seq[Artifact] =
    artifacts(defaultTypes, None)
  def artifacts(types: Set[Type]): Seq[Artifact] =
    artifacts(types, None)
  def artifacts(classifiers: Option[Seq[Classifier]]): Seq[Artifact] =
    artifacts(defaultTypes, classifiers)

  def artifacts(types: Set[Type], classifiers: Option[Seq[Classifier]]): Seq[Artifact] =
    artifacts(types, classifiers, classpathOrder = true)

  def artifacts(
    types: Set[Type],
    classifiers: Option[Seq[Classifier]],
    classpathOrder: Boolean
  ): Seq[Artifact] =
    dependencyArtifacts0(classifiers)
      .collect {
        case (_, Right(pub), artifact) if types(pub.`type`) =>
          artifact
      }
      .distinct

  @deprecated("Use dependencyArtifacts0 instead", "2.1.25")
  def dependencyArtifacts(): Seq[(Dependency, Publication, Artifact)] =
    dependencyArtifacts(None)

  @deprecated("Use dependencyArtifacts0 instead", "2.1.25")
  def dependencyArtifacts(
    classifiers: Option[Seq[Classifier]]
  ): Seq[(Dependency, Publication, Artifact)] =
    dependencyArtifacts(classifiers, classpathOrder = true)

  @deprecated("Use dependencyArtifacts0 instead", "2.1.25")
  def dependencyArtifacts(
    classifiers: Option[Seq[Classifier]],
    classpathOrder: Boolean
  ): Seq[(Dependency, Publication, Artifact)] =
    dependencyArtifacts0(classifiers, attributes = None, classpathOrder = classpathOrder).collect {
      case (dep, Right(pub), art) =>
        (dep, pub, art)
    }

  def dependencyArtifacts0(): Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] =
    dependencyArtifacts0(None)

  def dependencyArtifacts0(
    classifiers: Option[Seq[Classifier]]
  ): Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] =
    dependencyArtifacts0(classifiers, attributes = None, classpathOrder = true)

  def dependencyArtifacts0(
    classifiers: Option[Seq[Classifier]],
    attributes: Option[VariantSelector.AttributesBased],
    classpathOrder: Boolean
  ): Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] =
    for {
      dep <- {
        // need to keep reconciled versions to later on use projectCache0 when listing artifacts
        if (classpathOrder) orderedDependencies(keepReconciledVersions = true)
        else
          minimizedDependencies(withRetainedVersions = false, withReconciledVersions = true).toSeq
      }
      (source, proj) <- projectCache0
        .get(dep.moduleVersionConstraint)
        .toSeq

      classifiers0 =
        if (dep.attributes.classifier.isEmpty)
          classifiers
        else
          Some(classifiers.getOrElse(Nil) ++ Seq(dep.attributes.classifier))

      (pub, artifact) <- {
        val modArtifacts = source match {
          case modBased: ArtifactSource.ModuleBased =>
            modBased.moduleArtifacts(dep, proj, attributes).map {
              case (variantPub, art) =>
                (Left(variantPub), art)
            }
          case _ =>
            Nil
        }
        source.artifacts(dep, proj, classifiers0).map {
          case (pub, art) =>
            (Right(pub), art)
        } ++
          modArtifacts
      }
    } yield (dep, pub, artifact)

  @deprecated("Use the artifacts overload accepting types and classifiers instead", "1.1.0-M8")
  def classifiersArtifacts(classifiers: Seq[String]): Seq[Artifact] =
    artifacts(classifiers = Some(classifiers.map(Classifier(_))))

  @deprecated("Use artifacts overload accepting types and classifiers instead", "1.1.0-M8")
  def artifacts(withOptional: Boolean): Seq[Artifact] =
    artifacts()

  @deprecated("Use dependencyArtifacts overload accepting classifiers instead", "1.1.0-M8")
  def dependencyArtifacts(withOptional: Boolean): Seq[(Dependency, Artifact)] =
    dependencyArtifacts().map(t => (t._1, t._3))

  @deprecated("Use dependencyArtifacts overload accepting classifiers instead", "1.1.0-M8")
  def dependencyClassifiersArtifacts(classifiers: Seq[String]): Seq[(Dependency, Artifact)] =
    dependencyArtifacts(Some(classifiers.map(Classifier(_)))).map(t => (t._1, t._3))

  /** Returns errors on dependencies
    * @return
    *   errors
    */
  def errors0: Seq[(ModuleVersionConstraint, Seq[String])] = {
    val transitiveDepErrors = transitiveDependenciesAndErrors._1.map {
      case (dep, ex) =>
        (dep.moduleVersionConstraint, Seq(ex.message))
    }
    errorCache.toSeq ++ transitiveDepErrors
  }

  @deprecated("Use errors0 instead", "2.1.25")
  def errors: Seq[((Module, String), Seq[String])] =
    errors0.map {
      case ((mod, ver), value) =>
        ((mod, ver.asString), value)
    }

  @deprecated("Use errors0 instead", "1.1.0")
  def metadataErrors: Seq[((Module, String), Seq[String])] =
    errors0.map {
      case ((mod, v), messages) =>
        ((mod, v.asString), messages)
    }

  def dependenciesWithRetainedVersions: Set[Dependency] =
    dependencies.map { dep =>
      retainedVersions.get(dep.module).fold(dep) { v =>
        dep.withVersionConstraintConserve(VersionConstraint0.fromVersion(v))
      }
    }

  /** Removes from this `Resolution` dependencies that are not in `dependencies` neither brought
    * transitively by them.
    *
    * This keeps the versions calculated by this `Resolution`. The common dependencies of different
    * subsets will thus be guaranteed to have the same versions.
    *
    * @param dependencies:
    *   the dependencies to keep from this `Resolution`
    */
  def subset0(dependencies: Seq[Dependency]): Either[DependencyError, Resolution] = {

    def updateVersion(dep: Dependency): Dependency =
      updated(
        dep,
        withRetainedVersions = false,
        withReconciledVersions = true,
        withFallbackConfig = false
      )

    @tailrec def helper(current: Set[Dependency]): Either[DependencyError, Set[Dependency]] = {
      val extraDepsOrErrors = current.toSeq.map(finalDependencies0)
      val errors = extraDepsOrErrors.collect {
        case Left(err) => err
      }

      errors match {
        case Seq() =>

          val newDeps   = current ++ extraDepsOrErrors.flatMap(_.toSeq).flatten.map(updateVersion)
          val anyNewDep = (newDeps -- current).nonEmpty

          if (anyNewDep)
            helper(newDeps)
          else
            Right(newDeps)
        case Seq(first, others @ _*) =>
          for (other <- others)
            first.addSuppressed(other)
          Left(first)
      }
    }

    val dependencies0 = dependencies
      .map(withDefaultConfig(_, defaultConfiguration))
      .map(withNormalizedOptional)
      .map(updateVersion)

    val allDependenciesOrError = helper(dependencies0.toSet)
    allDependenciesOrError.map { allDependencies =>
      val subsetForceVersions = allDependencies.map(_.moduleVersionConstraint).toMap

      copyWithCache(
        rootDependencies = dependencies0,
        dependencySet = dependencySet.setValues(allDependencies)
        // don't know if something should be done about conflicts
      ).copy(forceVersions0 = subsetForceVersions ++ forceVersions0)
    }
  }

  @deprecated("Use subset0 instead", "2.1.25")
  def subset(dependencies: Seq[Dependency]): Resolution =
    subset0(dependencies).toTry.get
}
