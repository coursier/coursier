package coursier.core

import java.util.concurrent.ConcurrentMap
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable

sealed abstract class Overrides extends Product with Serializable {
  private val cache: ConcurrentMap[Any, Any] =
    new java.util.concurrent.ConcurrentHashMap[Any, Any]()
  private val cacheHits   = new AtomicInteger(0)
  private val cacheMisses = new AtomicInteger(0)
  private[core] def cached[T](key: Any)(f: => T): T = {
    var computed = false
    val fromCache = cache.computeIfAbsent(
      key,
      _ => { computed = true; f }
    ).asInstanceOf[T]
    (if (computed) cacheMisses else cacheHits).incrementAndGet()
    // DEBUG
    // println(s"cache stats: hits=${cacheHits.get()}, misses=${cacheMisses.get()}")
    // assert(fromCache == f, (fromCache, f))
    fromCache
  }

  def get(key: DependencyManagement.Key): Option[DependencyManagement.Values]
  def contains(key: DependencyManagement.Key): Boolean
  def isEmpty: Boolean
  def nonEmpty: Boolean = !isEmpty

  def maps: Seq[DependencyManagement.GenericMap] = Seq(map)
  private[coursier] def map: DependencyManagement.GenericMap
  def flatten: DependencyManagement.GenericMap =
    map

  def filter(f: (DependencyManagement.Key, DependencyManagement.Values) => Boolean): Overrides
  def map(
    f: (
      DependencyManagement.Key,
      DependencyManagement.Values
    ) => (DependencyManagement.Key, DependencyManagement.Values)
  ): Overrides
  private[coursier] def transform(f: (
    DependencyManagement.Key,
    DependencyManagement.Values
  ) => DependencyManagement.Values): Overrides
  def mapMap(
    f: DependencyManagement.GenericMap => Option[DependencyManagement.GenericMap]
  ): Overrides

  def hasProperties: Boolean
  private[core] def propertyEntries: Overrides.PropertyEntries =
    Overrides.EmptyPropertyEntries
  private[coursier] def mayContainGlobal: Boolean

  /** Global version constraints entries, extracted once per instance
    *
    * `Overrides` instances are typically shared by many dependencies, so caching this extraction
    * saves a full map traversal (and fake module creations) per dependency in `Resolution.merge0`.
    */
  private[core] final def globalVersionConstraints
    : Vector[(Module, coursier.version.VersionConstraint)] =
    cached("globalVersionConstraints") {
      val b = Vector.newBuilder[(Module, coursier.version.VersionConstraint)]
      import scala.collection.compat._
      map.foreachEntry { (k, v) =>
        if (v.global)
          b += k.fakeModule -> v.versionConstraint
      }
      b.result()
    }

  final lazy val enforceGlobalStrictVersions: Overrides =
    map { (k, v) =>
      (k, v.copy(global = true))
    }

  final def repr: String =
    if (isEmpty) "Overrides: none"
    else {
      def valueRepr(v: DependencyManagement.Values): String = {
        val parts = Seq.newBuilder[String]
        parts += v.versionConstraint.asString
        if (v.config.value.nonEmpty) parts += s"config:${v.config.value}"
        if (v.optional0.contains(true)) parts += "optional"
        if (v.global) parts += "global"
        val exclusionsPart =
          if (v.minimizedExclusions.isEmpty)
            ""
          else
            "\n" + v.minimizedExclusions.repr.linesWithSeparators.map("    " + _).mkString
        parts.result().mkString(" ") + exclusionsPart
      }

      val groupEntries: Seq[(DependencyManagement.Key, DependencyManagement.Values)] =
        flatten.toSeq.sortBy(e => (e._1.repr, e._2.versionConstraint.asString))

      val sectionLines = groupEntries.map {
        case (key, v) =>
          s"    ${key.repr}: ${valueRepr(v)}"
      }
      "Overrides:\n" + sectionLines.mkString("\n")
    }
}

object Overrides {
  private[core] final class PropertyEntries(
    val keysWithProperties: Array[(DependencyManagement.Key, DependencyManagement.Values)],
    val valsOnlyWithProperties: Array[(DependencyManagement.Key, DependencyManagement.Values)]
  ) {
    def isEmpty: Boolean = keysWithProperties.isEmpty && valsOnlyWithProperties.isEmpty
  }

  private val EmptyEntries: Array[(DependencyManagement.Key, DependencyManagement.Values)] =
    Array.empty
  private[core] val EmptyPropertyEntries = new PropertyEntries(EmptyEntries, EmptyEntries)

  private final case class Impl(
    map: DependencyManagement.GenericMap,
    override val mayContainGlobal: Boolean = true
  ) extends Overrides {

    override lazy val hashCode: Int = map.hashCode()

    override def equals(other: Any): Boolean =
      other match {
        case that: Impl => (this eq that) || (hashCode == that.hashCode && map == that.map)
        case _          => false
      }

    def get(key: DependencyManagement.Key): Option[DependencyManagement.Values] =
      map.get(key)
    def contains(key: DependencyManagement.Key): Boolean =
      map.contains(key)
    lazy val isEmpty: Boolean =
      map.forall(_._2.isEmpty)

    def filter(f: (DependencyManagement.Key, DependencyManagement.Values) => Boolean): Overrides = {
      val updatedMap = map.filter {
        case (k, v) =>
          f(k, v)
      }
      if (map.size == updatedMap.size) this
      else Overrides(updatedMap)
    }
    def map(
      f: (
        DependencyManagement.Key,
        DependencyManagement.Values
      ) => (DependencyManagement.Key, DependencyManagement.Values)
    ): Overrides = {
      var changed          = false
      var mayContainGlobal = false
      val updatedMap = map.map {
        case kv @ (k, v) =>
          // FIXME Key collisions after applying f?
          val updated = f(k, v)
          if (!changed && kv != updated)
            changed = true
          mayContainGlobal ||= updated._2.global
          updated
      }
      if (changed) Overrides.make(updatedMap.toMap, mayContainGlobal)
      else this
    }
    private[coursier] def transform(f: (
      DependencyManagement.Key,
      DependencyManagement.Values
    ) => DependencyManagement.Values): Overrides =
      map match {
        // GenericMap only has these type arguments
        case immMap: scala.collection.immutable.Map[
              DependencyManagement.Key @unchecked,
              DependencyManagement.Values @unchecked
            ] =>
          var mayContainGlobal = false
          val transformed = immMap.transform { (k, v) =>
            val newV = f(k, v)
            mayContainGlobal ||= newV.global
            newV
          }
          if (transformed eq map) this
          else Overrides.make(transformed, mayContainGlobal)
        case _ =>
          map((k, v) => (k, f(k, v)))
      }
    private[core] override lazy val propertyEntries: Overrides.PropertyEntries = {
      var keyProps: mutable.ArrayBuffer[(DependencyManagement.Key, DependencyManagement.Values)] =
        null
      var valProps: mutable.ArrayBuffer[(DependencyManagement.Key, DependencyManagement.Values)] =
        null
      import scala.collection.compat._
      map.foreachEntry { (k, v) =>
        if (k.hasProperties) {
          if (keyProps == null)
            keyProps =
              new mutable.ArrayBuffer[(DependencyManagement.Key, DependencyManagement.Values)](4)
          keyProps += ((k, v))
        }
        else if (v.hasProperties) {
          if (valProps == null)
            valProps =
              new mutable.ArrayBuffer[(DependencyManagement.Key, DependencyManagement.Values)](16)
          valProps += ((k, v))
        }
      }
      if (keyProps == null && valProps == null) Overrides.EmptyPropertyEntries
      else {
        val keysArr =
          if (keyProps == null) Overrides.EmptyEntries
          else if (keyProps.length == 1) keyProps.toArray
          else keyProps.sortBy(_._1.repr).toArray
        val valsArr =
          if (valProps == null) Overrides.EmptyEntries
          else valProps.toArray
        new Overrides.PropertyEntries(keysArr, valsArr)
      }
    }
    def hasProperties: Boolean = !propertyEntries.isEmpty
    def mapMap(
      f: DependencyManagement.GenericMap => Option[DependencyManagement.GenericMap]
    ): Overrides =
      f(map)
        .map(Overrides(_))
        .getOrElse(this)
  }

  private val empty0 = Impl(Map.empty, false)
  def empty: Overrides =
    empty0

  // Interning `Overrides` instances makes equality checks between equal instances cheap
  // (reference equality fast path), in particular when comparing the `Dependency` instances
  // holding them, and lets equal instances share their internal memoization cache.
  private[coursier] val instanceCache: java.util.concurrent.ConcurrentMap[Overrides, Overrides] =
    coursier.util.Cache.createCache()
  private def intern(overrides: Overrides): Overrides =
    coursier.util.Cache.cacheMethod(instanceCache)(overrides)

  private[core] def make(
    map: DependencyManagement.Map,
    mayContainGlobal: Boolean
  ): Overrides =
    if (map.isEmpty) empty0
    else intern(Impl(map, mayContainGlobal))

  def apply(map: DependencyManagement.GenericMap): Overrides = {
    val emptyCount = map.valuesIterator.count(_.isEmpty)
    if (emptyCount == map.size) empty
    else if (emptyCount == 0) intern(Impl(map.toMap))
    else intern(Impl(map.filter(!_._2.isEmpty).toMap))
  }

  def add(overrides: Overrides): Overrides =
    if (overrides.isEmpty) empty0
    else overrides
  def add(overrides1: Overrides, overrides2: Overrides): Overrides = {
    val overrides1IsEmpty = overrides1.isEmpty
    val overrides2IsEmpty = overrides2.isEmpty
    (overrides1IsEmpty, overrides2IsEmpty) match {
      case (true, true)  => empty0
      case (true, false) => overrides2
      case (false, true) => overrides1
      case _ =>
        val temp =
          DependencyManagement.addAll0(
            Map.empty,
            Seq(overrides1.map, overrides2.map)
          )
        if (!temp.changedFromHead)
          overrides1
        else if (temp.map == overrides2.map)
          overrides2
        else
          make(temp.map, temp.mayContainGlobal)
    }
  }
  def add(overrides: Overrides*): Overrides =
    overrides.filter(_.nonEmpty) match {
      case Seq()     => empty
      case Seq(elem) => elem
      case more =>
        val addAllResult = DependencyManagement.addAll0(
          Map.empty[DependencyManagement.Key, DependencyManagement.Values],
          more.map(_.map)
        )
        if (!addAllResult.changedFromHead)
          more.head
        else
          make(addAllResult.map, addAllResult.mayContainGlobal)
    }
}
