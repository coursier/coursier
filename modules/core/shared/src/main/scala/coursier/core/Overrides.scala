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
  private[core] def filterByKeepVariant(keepVariant: Variant => Boolean): Overrides =
    filter { (_, v) =>
      v.config.isEmpty || keepVariant(Variant.Configuration(v.config))
    }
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
  private[core] def entriesHash: Int =
    Overrides.computeEntriesHash(map)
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

    private var hasPrecomputedHash: Boolean = false
    private var precomputedEntriesHash: Int = 0

    private[Overrides] def withPrecomputedEntriesHash(eh: Int): this.type = {
      precomputedEntriesHash = eh
      hasPrecomputedHash = true
      this
    }

    private[core] override lazy val entriesHash: Int =
      if (hasPrecomputedHash) precomputedEntriesHash
      else Overrides.computeEntriesHash(map)

    override lazy val hashCode: Int =
      Overrides.finalizeMapHash(entriesHash, map.size)

    override def equals(other: Any): Boolean =
      other match {
        case that: Impl =>
          (this eq that) ||
          (map.size == that.map.size && hashCode == that.hashCode && map == that.map)
        case _ => false
      }

    def get(key: DependencyManagement.Key): Option[DependencyManagement.Values] =
      map.get(key)
    def contains(key: DependencyManagement.Key): Boolean =
      map.contains(key)
    lazy val isEmpty: Boolean =
      map.forall(_._2.isEmpty)

    private[core] lazy val distinctNonEmptyConfigs: Set[Configuration] = {
      val b = Set.newBuilder[Configuration]
      import scala.collection.compat._
      map.foreachEntry { (_, v) =>
        if (v.config.nonEmpty)
          b += v.config
      }
      b.result()
    }

    private[core] override def filterByKeepVariant(keepVariant: Variant => Boolean): Overrides = {
      val configs = distinctNonEmptyConfigs
      if (configs.isEmpty)
        this
      else {
        var allKept = true
        val it      = configs.iterator
        while (it.hasNext && allKept) {
          val c = it.next()
          if (!keepVariant(Variant.Configuration(c)))
            allKept = false
        }
        if (allKept) this
        else {
          val keptConfigs = configs.filter(c => keepVariant(Variant.Configuration(c)))
          cached(("filterByConfigs", keptConfigs)) {
            val b    = Map.newBuilder[DependencyManagement.Key, DependencyManagement.Values]
            var eh   = 0
            var kept = 0
            import scala.collection.compat._
            map.foreachEntry { (k, v) =>
              if (v.config.isEmpty || keptConfigs.contains(v.config)) {
                b += (k -> v)
                eh += Overrides.entryHash(k, v)
                kept += 1
              }
            }
            if (kept == map.size) this
            else Overrides.makeWithEntriesHash(b.result(), mayContainGlobal, eh)
          }
        }
      }
    }

    def filter(f: (DependencyManagement.Key, DependencyManagement.Values) => Boolean): Overrides =
      if (map.isEmpty) this
      else {
        val updatedMap = map.filter {
          case (k, v) =>
            f(k, v)
        }
        if (map.size == updatedMap.size) this
        else Overrides.make(updatedMap.toMap, mayContainGlobal)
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
          var eh               = 0
          val transformed = immMap.transform { (k, v) =>
            val newV = f(k, v)
            mayContainGlobal ||= newV.global
            eh += Overrides.entryHash(k, newV)
            newV
          }
          if (transformed eq map) this
          else Overrides.makeWithEntriesHash(transformed, mayContainGlobal, eh)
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

  private[core] def entryHash(
    key: DependencyManagement.Key,
    values: DependencyManagement.Values
  ): Int =
    scala.util.hashing.MurmurHash3.finalizeHash(
      scala.util.hashing.MurmurHash3.mix(key.hashCode, values.hashCode),
      2
    )

  private[core] def computeEntriesHash(map: DependencyManagement.GenericMap): Int = {
    var h = 0
    import scala.collection.compat._
    map.foreachEntry { (k, v) =>
      h += entryHash(k, v)
    }
    h
  }

  private def finalizeMapHash(entriesHash: Int, size: Int): Int =
    scala.util.hashing.MurmurHash3.finalizeHash(entriesHash, size)

  private val empty0 =
    Impl(Map.empty, mayContainGlobal = false).withPrecomputedEntriesHash(0)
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

  private[core] def makeWithEntriesHash(
    map: DependencyManagement.Map,
    mayContainGlobal: Boolean,
    entriesHash: Int
  ): Overrides =
    if (map.isEmpty) empty0
    else intern(Impl(map, mayContainGlobal).withPrecomputedEntriesHash(entriesHash))

  def apply(map: DependencyManagement.GenericMap): Overrides =
    if (map.isEmpty) empty0
    else {
      var emptyCount       = 0
      var mayContainGlobal = false
      var eh               = 0
      import scala.collection.compat._
      map.foreachEntry { (k, v) =>
        if (v.isEmpty)
          emptyCount += 1
        else {
          if (v.global) mayContainGlobal = true
          eh += entryHash(k, v)
        }
      }
      if (emptyCount == map.size) empty0
      else if (emptyCount == 0)
        intern(Impl(map.toMap, mayContainGlobal).withPrecomputedEntriesHash(eh))
      else
        intern(Impl(
          map.filter(!_._2.isEmpty).toMap,
          mayContainGlobal
        ).withPrecomputedEntriesHash(eh))
    }

  def add(overrides: Overrides): Overrides =
    if (overrides.isEmpty) empty0
    else overrides
  def add(overrides1: Overrides, overrides2: Overrides): Overrides =
    if (overrides1 eq overrides2) overrides1
    else if (overrides1.isEmpty) overrides2
    else if (overrides2.isEmpty) overrides1
    else {
      val m1        = overrides1.map
      val m2        = overrides2.map
      val s1        = m1.size
      val s2        = m2.size
      val mayGlobal = overrides1.mayContainGlobal || overrides2.mayContainGlobal
      import scala.collection.compat._

      (m1, m2) match {
        case (
              im1: scala.collection.immutable.Map[
                DependencyManagement.Key @unchecked,
                DependencyManagement.Values @unchecked
              ],
              _
            ) if s2 <= 16 || s2 * 4 <= s1 =>
          var acc     = im1
          var changed = false
          var eh      = 0
          m2.foreachEntry { (key, incoming) =>
            val prev = acc.getOrElse(key, null)
            if (prev != null) {
              val composed = prev.orElse(incoming)
              if (composed != prev) {
                if (!changed) {
                  eh = overrides1.entriesHash
                  changed = true
                }
                eh = eh - entryHash(key, prev) + entryHash(key, composed)
                acc = acc.updated(key, composed)
              }
            }
            else {
              if (!changed) {
                eh = overrides1.entriesHash
                changed = true
              }
              eh += entryHash(key, incoming)
              acc = acc.updated(key, incoming)
            }
          }
          if (!changed) overrides1
          else makeWithEntriesHash(acc, mayGlobal, eh)

        case (
              _,
              im2: scala.collection.immutable.Map[
                DependencyManagement.Key @unchecked,
                DependencyManagement.Values @unchecked
              ]
            ) if s1 <= 16 || s1 * 4 <= s2 =>
          var acc     = im2
          var changed = false
          var eh      = 0
          m1.foreachEntry { (key, incoming) =>
            val prev = acc.getOrElse(key, null)
            if (prev != null) {
              val composed = incoming.orElse(prev)
              if (composed != prev) {
                if (!changed) {
                  eh = overrides2.entriesHash
                  changed = true
                }
                eh = eh - entryHash(key, prev) + entryHash(key, composed)
                acc = acc.updated(key, composed)
              }
            }
            else {
              if (!changed) {
                eh = overrides2.entriesHash
                changed = true
              }
              eh += entryHash(key, incoming)
              acc = acc.updated(key, incoming)
            }
          }
          if (!changed) overrides2
          else makeWithEntriesHash(acc, mayGlobal, eh)

        case _ =>
          val temp =
            DependencyManagement.addAll0(
              Map.empty,
              Seq(m1, m2)
            )
          if (!temp.changedFromHead)
            overrides1
          else if (temp.map == m2)
            overrides2
          else
            make(temp.map, temp.mayContainGlobal)
      }
    }
  def add(overrides: Overrides*): Overrides =
    overrides.filter(_.nonEmpty) match {
      case Seq()     => empty
      case Seq(elem) => elem
      case Seq(a, b) => add(a, b)
      case more =>
        val last     = more.last
        val lastSize = last.map.size
        var initSize = 0
        val initIt   = more.iterator
        var i        = 0
        val initLen  = more.length - 1
        while (i < initLen) {
          initSize += initIt.next().map.size
          i += 1
        }
        if (lastSize >= initSize * 2) {
          // Common case in withDependencyManagement: small own depMgmt / BOMs overlaid on a large
          // parent Overrides. Left-to-right associativity is preserved by merging the small prefix
          // first and then overlaying it onto the large last map.
          val prefix = add(more.init: _*)
          add(prefix, last)
        }
        else {
          val headSize = more.head.map.size
          val tailSize = initSize + lastSize - headSize
          if (headSize >= tailSize * 4)
            more.tail.foldLeft(more.head)(add(_, _))
          else {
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
    }
}
