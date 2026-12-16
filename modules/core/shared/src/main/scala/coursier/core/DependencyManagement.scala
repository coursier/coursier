package coursier.core

import coursier.version.{
  VersionConstraint => VersionConstraint0,
  VersionInterval => VersionInterval0
}
import dataclass.{data, since}

import scala.collection.mutable

object DependencyManagement {
  type Map        = scala.collection.immutable.Map[Key, Values]
  type GenericMap = scala.collection.Map[Key, Values]

  @data(
    cachedHashCode = true,
    deprecatedSetters = true,
    deprecatedSettersMessage = "Use copy instead",
    deprecatedSettersSince = "2.1.25"
  ) case class Key(
    organization: Organization,
    name: ModuleName,
    `type`: Type,
    classifier: Classifier
  ) {
    override def toString: String =
      ToStringHelper(this)

    private[coursier] lazy val hasProperties =
      organization.value.indexOf("${") >= 0 ||
      name.value.indexOf("${") >= 0 ||
      `type`.value.indexOf("${") >= 0 ||
      classifier.value.indexOf("${") >= 0

    def map(f: String => String): Key =
      f match {
        case _: PropertyExpr.Substitution if !hasProperties =>
          this
        case _ =>
          val newOrg        = organization.map(f)
          val newName       = name.map(f)
          val newType       = `type`.map(f)
          val newClassifier = classifier.map(f)
          if (
            organization != newOrg || name != newName || `type` != newType || classifier != newClassifier
          )
            Key(
              organization = newOrg,
              name = newName,
              `type` = newType,
              classifier = newClassifier
            )
          else
            this
      }

    def fakeModule: Module =
      Module(organization, name, Map.empty)

    // Mainly there for sorting purposes
    def repr: String =
      s"${organization.value}:${name.value}:${`type`.value}:${classifier.value}"
  }

  object Key {
    def from(dep: Dependency): Key =
      dep.depManagementKey
  }

  @data(
    cachedHashCode = true,
    deprecatedSetters = true,
    deprecatedSettersMessage = "Use copy instead",
    deprecatedSettersSince = "2.1.25"
  ) case class Values(
    config: Configuration,
    versionConstraint: VersionConstraint0,
    minimizedExclusions: MinimizedExclusions,
    optional0: Option[Boolean],
    @since
    global: Boolean = false
  ) {

    @deprecated("Use optional0 instead", "2.1.25")
    def optional: Boolean =
      optional0.getOrElse(false)

    def withOptional(optional: Boolean): Values =
      copy(optional0 = Some(optional))

    @deprecated("Use the override accepting a VersionConstraint instead", "2.1.25")
    def this(
      config: Configuration,
      version: String,
      minimizedExclusions: MinimizedExclusions,
      optional: Boolean
    ) = this(
      config,
      VersionConstraint0(version),
      minimizedExclusions,
      Some(optional)
    )

    @deprecated("Use versionConstraint instead", "2.1.25")
    def version: String =
      versionConstraint.asString
    @deprecated("Use withVersionConstraint instead", "2.1.25")
    def withVersion(newVersion: String): Values =
      if (newVersion == version) this
      else copy(versionConstraint = VersionConstraint0(newVersion))

    def isEmpty: Boolean =
      config.value.isEmpty && versionConstraint.asString.isEmpty && minimizedExclusions.isEmpty && optional0.isEmpty
    def fakeDependency(key: Key): Dependency =
      Dependency(
        key.fakeModule,
        versionConstraint,
        VariantSelector.ConfigurationBased(config),
        minimizedExclusions,
        Publication("", key.`type`, Extension.empty, key.classifier),
        optional0 = optional0,
        transitive = true
      )
    def orElse(other: Values): Values = {
      val newConfig = if (config.value.isEmpty) other.config else config
      val newVersion =
        if (versionConstraint.asString.isEmpty) other.versionConstraint else versionConstraint
      val newExcl     = other.minimizedExclusions.join(minimizedExclusions)
      val newOptional = optional0.orElse(other.optional0)
      if (
        config != newConfig || versionConstraint != newVersion || minimizedExclusions != newExcl || optional0 != newOptional
      )
        Values(
          newConfig,
          newVersion,
          newExcl,
          newOptional
        )
      else
        this
    }
    private lazy val parsedConfig = config.parsedValue
    def mapButVersion(f: String => String): Values =
      f match {
        case s: PropertyExpr.Substitution =>
          if (!hasProperties) this
          else {
            val newConfig =
              if (config.value.indexOf("${") >= 0)
                Configuration(s.applyWithPropertyExpr(parsedConfig))
              else config
            val newExcl =
              if (minimizedExclusions.hasProperties) minimizedExclusions.map(s)
              else minimizedExclusions
            if (config != newConfig || minimizedExclusions != newExcl)
              Values(
                config = newConfig,
                versionConstraint = versionConstraint,
                minimizedExclusions = newExcl,
                // FIXME This might have been a string like "${some-prop}" initially :/
                optional0 = optional0,
                global = global
              )
            else
              this
          }
        case _ =>
          val newConfig = Configuration(parsedConfig.applySubstitution(f))
          val newExcl   = minimizedExclusions.map(f)
          if (config != newConfig || minimizedExclusions != newExcl)
            Values(
              config = newConfig,
              versionConstraint = versionConstraint,
              minimizedExclusions = newExcl,
              // FIXME This might have been a string like "${some-prop}" initially :/
              optional0 = optional0,
              global = global
            )
          else
            this
      }
    private lazy val parsedVersionConstraint = PropertyExpr.parse(versionConstraint.asString)
    def mapVersion(f: String => String): Values =
      f match {
        case s: PropertyExpr.Substitution =>
          if (versionConstraint.asString.indexOf("${") < 0) this
          else {
            val newVersion = s.applyWithPropertyExpr(parsedVersionConstraint)
            if (versionConstraint.asString == newVersion) this
            else copy(versionConstraint = VersionConstraint0(newVersion))
          }
        case _ =>
          val newVersion = parsedVersionConstraint.applySubstitution(f)
          if (versionConstraint.asString == newVersion) this
          else copy(versionConstraint = VersionConstraint0(newVersion))
      }
    val hasProperties = config.value.indexOf("${") >= 0 ||
      versionConstraint.asString.indexOf("${") >= 0 ||
      minimizedExclusions.hasProperties
    override def toString(): String = {
      val optionalString = optional0 match {
        case None        => "false"
        case Some(true)  => "true"
        case Some(false) => "Some(false)"
      }
      var fields = Seq(
        config.toString,
        versionConstraint.toString,
        minimizedExclusions.toString,
        optionalString
      )
      if (global)
        fields = fields :+ global.toString
      fields.mkString("Values(", ", ", ")")
    }
  }

  object Values {
    val empty = Values(
      config = Configuration.empty,
      versionConstraint = VersionConstraint0.empty,
      minimizedExclusions = MinimizedExclusions.zero,
      optional0 = None
    )

    def from(config: Configuration, dep: Dependency): Values =
      Values(
        config,
        dep.versionConstraint,
        dep.minimizedExclusions,
        dep.optional0
      )

    @deprecated("Use the override accepting an Option[Boolean] instead", "2.1.25")
    def apply(
      config: Configuration,
      versionConstraint: VersionConstraint0,
      minimizedExclusions: MinimizedExclusions,
      optional: Boolean
    ): Values =
      apply(config, versionConstraint, minimizedExclusions, Some(optional))

    @deprecated("Use the override accepting a VersionConstraint instead", "2.1.25")
    def apply(
      config: Configuration,
      version: String,
      minimizedExclusions: MinimizedExclusions,
      optional: Boolean
    ): Values = Values(
      config,
      VersionConstraint0(version),
      minimizedExclusions,
      Some(optional)
    )
  }

  def entry(config: Configuration, dep: Dependency): (Key, Values) =
    (Key.from(dep), Values.from(config, dep))

  /** Converts a sequence of dependency management entries to a dependency management map
    *
    * The map having at most one value per key, rather than possibly several in the sequence
    *
    * This composes the values together, keeping the version of the first one, and adding their
    * exclusions if `composeValues` is true (the default). In particular, this respects the order of
    * values in the incoming sequence, and makes sure the values in the initial map go before those
    * of the sequence.
    */
  def add(
    initialMap: Map,
    entries: Seq[(Key, Values)],
    composeValues: Boolean = true
  ): Map =
    if (entries.isEmpty)
      initialMap
    else {
      val b = new mutable.HashMap[Key, Values]
      b.sizeHint(initialMap.size + entries.length)
      b ++= initialMap
      val it = entries.iterator
      while (it.hasNext) {
        val (key0, incomingValues) = it.next()
        val newValues = b.get(key0) match {
          case Some(previousValues) =>
            if (composeValues) previousValues.orElse(incomingValues)
            else previousValues
          case None =>
            incomingValues
        }
        b += ((key0, newValues))
      }
      b.result().toMap
    }

  def addAll(
    initialMap: Map,
    entries: Seq[GenericMap],
    composeValues: Boolean = true
  ): GenericMap = addAll0(initialMap, entries.map(_.toMap), composeValues).map

  private[coursier] case class AddAllResult(
    map: Map,
    mayContainGlobal: Boolean,
    changedFromHead: Boolean
  )
  private[coursier] def addAll0(
    initialMap: Map,
    entries: Seq[GenericMap],
    composeValues: Boolean = true
  ): AddAllResult = {
    var mayContainGlobal = false
    // whether the result differs from the first non-empty map, allowing callers to
    // keep the original instance (and skip a full map comparison) when it doesn't
    var changedFromHead = false
    val builder: coursier.util.HashMapBuilder[Key, Values] =
      coursier.util.HashMapBuilderFactory.apply

    val allEntries = if (initialMap.isEmpty) entries.toList else initialMap :: entries.toList
    allEntries match {
      case head :: tail =>
        builder.addAll(head)
        val headValuesIt = head.valuesIterator
        while (headValuesIt.hasNext && !mayContainGlobal)
          if (headValuesIt.next().global)
            mayContainGlobal = true
        val it = tail.iterator
        while (it.hasNext) {
          val map: collection.Map[Key, Values] = it.next()
          import scala.collection.compat._
          map.foreachEntry {
            (key, incoming) =>

              val prev = builder.getOrNull(key)

              if (prev != null) {
                if (composeValues) {
                  val composed = prev.orElse(incoming)
                  if (composed != prev) {
                    mayContainGlobal ||= composed.global
                    changedFromHead = true
                    builder.add(key, composed)
                  }
                }
              }
              else {
                mayContainGlobal ||= incoming.global
                changedFromHead = true
                builder.add(key, incoming)
              }
          }
        }

      case Nil =>

    }
    AddAllResult(builder.result(), mayContainGlobal, changedFromHead)
  }

  def addDependencies(
    map: Map,
    deps: Seq[(Configuration, Dependency)],
    composeValues: Boolean = true
  ): Map =
    add(
      map,
      deps.map {
        case (config, dep) =>
          entry(config, dep)
      },
      composeValues = composeValues
    )
}
