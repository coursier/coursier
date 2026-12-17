package coursier.core

import coursier.core.Exclusions.{allOrganizations, allNames}
import dataclass.data

/** This file defines a special-purpose structure for exclusions that has the following
  * properties/goals:
  *   - The exclusion data is always minimized (minimized meaning overlapping rules are removed)
  *   - The data structure is split into various cases, optimizing common cases for join/meet
  *   - The hashcode is cached, such that recalculating the hashcode for these exclusions is cached.
  */
object MinimizedExclusions {

  val zero = MinimizedExclusions(ExcludeNone)
  val one  = MinimizedExclusions(ExcludeAll)

  sealed abstract class ExclusionData extends Product with Serializable {
    def apply(org: Organization, module: ModuleName): Boolean

    def join(other: ExclusionData): ExclusionData
    def meet(other: ExclusionData): ExclusionData

    def partitioned()
      : (Boolean, Set[Organization], Set[ModuleName], Set[(Organization, ModuleName)])
    def map(f: String => String): ExclusionData

    def size(): Int

    def subsetOf(other: ExclusionData): Boolean

    def toSet(): Set[(Organization, ModuleName)]

    def hasProperties: Boolean

    def repr: String
  }

  case object ExcludeNone extends ExclusionData {
    override def apply(org: Organization, module: ModuleName): Boolean = true

    override def join(other: ExclusionData): ExclusionData = other
    override def meet(other: ExclusionData): ExclusionData = ExcludeNone
    override def partitioned()
      : (Boolean, Set[Organization], Set[ModuleName], Set[(Organization, ModuleName)]) =
      (false, Set.empty, Set.empty, Set.empty)
    override def map(f: String => String): ExclusionData = ExcludeNone

    override def size(): Int                              = 0
    override def subsetOf(other: ExclusionData): Boolean  = true
    override def toSet(): Set[(Organization, ModuleName)] = Set.empty

    def hasProperties: Boolean = false

    def repr: String = "Exclusions: none"
  }

  case object ExcludeAll extends ExclusionData {
    override def apply(org: Organization, module: ModuleName): Boolean = false

    override def join(other: ExclusionData): ExclusionData = ExcludeAll
    override def meet(other: ExclusionData): ExclusionData = other

    override def partitioned()
      : (Boolean, Set[Organization], Set[ModuleName], Set[(Organization, ModuleName)]) =
      (true, Set.empty, Set.empty, Set.empty)
    override def map(f: String => String): ExclusionData = ExcludeAll

    override def size(): Int                              = Int.MaxValue
    override def subsetOf(other: ExclusionData): Boolean  = other == ExcludeAll
    private val _toSet: Set[(Organization, ModuleName)]   = Set((allOrganizations, allNames))
    override def toSet(): Set[(Organization, ModuleName)] = _toSet

    def hasProperties: Boolean = false

    def repr: String = "Exclusions: *:*"
  }

  @data(
    deprecatedSetters = true,
    deprecatedSettersMessage = "Use copy instead",
    deprecatedSettersSince = "2.1.25"
  ) case class ExcludeSpecific(
    byOrg: Set[Organization],
    byModule: Set[ModuleName],
    specific: Set[(Organization, ModuleName)]
  ) extends ExclusionData {

    assert(byOrg.nonEmpty || byModule.nonEmpty || specific.nonEmpty)

    override def toString: String =
      ToStringHelper(this)

    override def apply(org: Organization, module: ModuleName): Boolean =
      (byModule.isEmpty || !byModule(module)) &&
      (byOrg.isEmpty || !byOrg(org)) &&
      (specific.isEmpty || !specific((org, module)))

    override def join(other: ExclusionData): ExclusionData =
      other match {
        case ExcludeNone => this
        case ExcludeAll  => ExcludeAll
        case other: ExcludeSpecific =>
          if (this eq other) this
          else if (
            byOrg.isEmpty && other.byOrg.isEmpty && byModule.isEmpty && other.byModule.isEmpty
          ) {
            val joinedSpecific =
              if (specific.size >= other.specific.size) specific ++ other.specific
              else other.specific ++ specific
            if (joinedSpecific.size == specific.size) this
            else if (joinedSpecific.size == other.specific.size) other
            else ExcludeSpecific(byOrg, byModule, joinedSpecific)
          }
          else {
            val joinedByOrg =
              if (other.byOrg.isEmpty) byOrg
              else if (byOrg.isEmpty) other.byOrg
              else if (byOrg.size >= other.byOrg.size) byOrg ++ other.byOrg
              else other.byOrg ++ byOrg
            val joinedByModule =
              if (other.byModule.isEmpty) byModule
              else if (byModule.isEmpty) other.byModule
              else if (byModule.size >= other.byModule.size) byModule ++ other.byModule
              else other.byModule ++ byModule

            val thisSpecific =
              if (other.byOrg.isEmpty && other.byModule.isEmpty) specific
              else
                specific.filter { case (org, module) =>
                  !other.byOrg(org) && !other.byModule(module)
                }
            val otherSpecific =
              if (byOrg.isEmpty && byModule.isEmpty) other.specific
              else
                other.specific.filter { case (org, module) =>
                  !byOrg(org) && !byModule(module)
                }
            val joinedSpecific =
              if (otherSpecific.isEmpty) thisSpecific
              else if (thisSpecific.isEmpty) otherSpecific
              else if (thisSpecific.size >= otherSpecific.size) thisSpecific ++ otherSpecific
              else otherSpecific ++ thisSpecific

            if (
              joinedByOrg.size == byOrg.size &&
              joinedByModule.size == byModule.size &&
              thisSpecific.size == specific.size &&
              joinedSpecific.size == specific.size
            )
              this
            else if (
              joinedByOrg.size == other.byOrg.size &&
              joinedByModule.size == other.byModule.size &&
              otherSpecific.size == other.specific.size &&
              joinedSpecific.size == other.specific.size
            )
              other
            else
              ExcludeSpecific(joinedByOrg, joinedByModule, joinedSpecific)
          }
      }

    override def meet(other: ExclusionData): ExclusionData =
      other match {
        case ExcludeNone => this
        case ExcludeAll  => ExcludeAll
        case other: ExcludeSpecific =>
          val metByOrg    = byOrg intersect other.byOrg
          val metByModule = byModule intersect other.byModule

          val metSpecific =
            specific.filter { case e @ (org, module) =>
              other.byOrg(org) || other.byModule(module) || other.specific(e)
            } ++
              other.specific.filter { case e @ (org, module) =>
                byOrg(org) || byModule(module) || specific(e)
              }

          if (metByOrg.isEmpty && metByModule.isEmpty && metSpecific.isEmpty)
            ExcludeNone
          else
            ExcludeSpecific(metByOrg, metByModule, metSpecific)
      }

    override def partitioned()
      : (Boolean, Set[Organization], Set[ModuleName], Set[(Organization, ModuleName)]) =
      (false, byOrg, byModule, specific)

    override def map(f: String => String): ExclusionData =
      f match {
        case _: PropertyExpr.Substitution if !hasProperties =>
          this
        case _ =>
          ExcludeSpecific(
            byOrg.map(_.map(f)),
            byModule.map(_.map(f)),
            specific.map { case (org, module) =>
              org.map(f) -> module.map(f)
            }
          )
      }

    override def size(): Int =
      if (byOrg.nonEmpty || byModule.nonEmpty) Int.MaxValue - 1
      else specific.size

    override def subsetOf(other: ExclusionData): Boolean =
      other match {
        case ExcludeNone => false
        case ExcludeAll  => true
        case other: ExcludeSpecific =>
          byOrg.subsetOf(other.byOrg) &&
          byModule.subsetOf(other.byModule) &&
          specific.forall {
            case orgName @ (org, name) =>
              other.byOrg.contains(org) ||
              other.byModule.contains(name) ||
              other.specific.contains(orgName)
          }
      }

    private lazy val _toSet = {
      val b = Set.newBuilder[(Organization, ModuleName)]
      byOrg.foreach(org => b.+=((org, allNames)))
      byModule.foreach(name => b.+=((allOrganizations, name)))
      b ++= specific
      b.result()
    }

    override def toSet(): Set[(Organization, ModuleName)] = _toSet

    lazy val hasProperties: Boolean =
      byOrg.exists(_.value.indexOf("${") >= 0) ||
      byModule.exists(_.value.indexOf("${") >= 0) ||
      specific.exists(t => t._1.value.indexOf("${") >= 0 || t._2.value.indexOf("${") >= 0)

    def repr: String = {
      val entries =
        byOrg.toVector.sortBy(_.value).map(o => s"${o.value}:*") ++
          byModule.toVector.sortBy(_.value).map(m => s"*:${m.value}") ++
          specific.toVector
            .sortBy(e => (e._1.value, e._2.value))
            .map {
              case (o, m) =>
                s"${o.value}:${m.value}"
            }
      if (entries.lengthCompare(1) == 0)
        s"Exclusions: ${entries.head}"
      else
        "Exclusions:\n" + entries.map("  " + _).mkString("\n")
    }
  }

  def apply(exclusions: Set[(Organization, ModuleName)]): MinimizedExclusions =
    if (exclusions.isEmpty)
      zero
    else {

      val excludeByOrg0  = Set.newBuilder[Organization]
      val excludeByName0 = Set.newBuilder[ModuleName]
      val remaining0     = Set.newBuilder[(Organization, ModuleName)]

      val it    = exclusions.iterator
      var isOne = false
      while (it.hasNext && !isOne) {
        val excl = it.next()
        if (excl._1 == allOrganizations)
          if (excl._2 == allNames)
            isOne = true
          else
            excludeByName0 += excl._2
        else if (excl._2 == allNames)
          excludeByOrg0 += excl._1
        else
          remaining0 += excl
      }

      if (isOne)
        one
      else
        MinimizedExclusions(ExcludeSpecific(
          excludeByOrg0.result(),
          excludeByName0.result(),
          remaining0.result()
        ))
    }
}

@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class MinimizedExclusions(data: MinimizedExclusions.ExclusionData) {
  def apply(org: Organization, module: ModuleName): Boolean = data(org, module)

  def join(other: MinimizedExclusions): MinimizedExclusions = {
    val newData = data.join(other.data)
    // If no data was changed, no need to construct a new instance and create a new hashcode
    if (newData eq this.data)
      this
    else if (newData eq other.data)
      other
    else
      MinimizedExclusions(newData)
  }

  def meet(other: MinimizedExclusions): MinimizedExclusions = {
    val newData = data.meet(other.data)
    // If no data was changed, no need to construct a new instance and create a new hashcode
    if (newData eq this.data)
      this
    else if (newData eq other.data)
      other
    else
      MinimizedExclusions(newData)
  }

  def map(f: String => String): MinimizedExclusions = {
    val newData = data.map(f)
    // If no data was changed, no need to construct a new instance and create a new hashcode
    if (newData eq this.data)
      this
    else
      MinimizedExclusions(newData)
  }

  def partitioned()
    : (Boolean, Set[Organization], Set[ModuleName], Set[(Organization, ModuleName)]) =
    data.partitioned()

  def isEmpty: Boolean = data == MinimizedExclusions.ExcludeNone

  def nonEmpty: Boolean = data != MinimizedExclusions.ExcludeNone

  def size(): Int = data.size()

  def subsetOf(other: MinimizedExclusions): Boolean = data.subsetOf(other.data)

  def toSet(): Set[(Organization, ModuleName)] = data.toSet()

  def toVector(): Vector[(Organization, ModuleName)] = data.toSet().toVector

  def toSeq(): Seq[(Organization, ModuleName)] = data.toSet().toSeq

  final override lazy val hashCode = data.hashCode()

  def hasProperties: Boolean =
    data.hasProperties

  def repr: String = data.repr
}
