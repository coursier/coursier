package coursier.core

import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable

private[coursier] sealed abstract class PropertyExpr {
  def hasProperties: Boolean = this match {
    case PropertyLiteral(_)      => false
    case PropertyReference(_, _) => true
    case Composite(_, _)         => true
  }

  private def rawValue0: String = this match {
    case PropertyLiteral(value)         => value
    case PropertyReference(_, rawValue) => rawValue
    case Composite(_, rawValue)         => rawValue
  }

  final def substitute(lookup: PropertyValueLookup, trim: Boolean): String =
    try
      this match {
        case PropertyLiteral(value) =>
          value
        case PropertyReference(name, rawValue) =>
          val resolvedExpr = lookup.lookupOrNull(name)
          if (resolvedExpr == null) rawValue
          else {
            val result = resolvedExpr match {
              case PropertyLiteral(v) => v
              case spe: SimplePropertyExpr =>
                PropertyExpr.resolvePartToString(
                  spe,
                  lookup,
                  trim,
                  Nil,
                  1,
                  new PropertyExpr.ExpansionState
                )
              case Composite(ps, _) => PropertyExpr.renderSubstitutions(
                  rawValue,
                  ps,
                  lookup,
                  trim,
                  Nil,
                  forceSubstitute = true,
                  1
                )
            }
            if (trim) result.trim else result
          }
        case Composite(parts, rawValue) =>
          PropertyExpr.renderSubstitutions(rawValue, parts, lookup, trim)
      }
    catch {
      case _: PropertyExpr.CyclicPropertyException =>
        rawValue0
      case _: PropertyExpr.PropertyExpansionLimitException =>
        rawValue0
    }

  final def applySubstitution(f: String => String): String =
    f match {
      case s: PropertyExpr.Substitution =>
        s.applyWithPropertyExpr(this)
      case _ =>
        f(rawValue0)
    }
}

private sealed abstract class SimplePropertyExpr extends PropertyExpr

private final case class PropertyLiteral(value: String) extends SimplePropertyExpr

private final case class PropertyReference(name: String, rawValue: String)
    extends SimplePropertyExpr

private final case class Composite(parts: Array[SimplePropertyExpr], rawValue: String)
    extends PropertyExpr

private[coursier] object PropertyExpr {
  private val InterpolationStartToken = "${"
  private val InterpolationEndToken   = "}"

  def applySubstitution(value: String, f: String => String): String = f match {
    case s: Substitution =>
      s.apply(value)
    case _ => f(value)
  }

  final class Substitution(lookup: PropertyValueLookup, trim: Boolean) extends (String => String) {
    override def apply(v1: String): String =
      if (v1.indexOf(InterpolationStartToken) < 0) v1
      else PropertyExpr.parse(v1).substitute(lookup, trim)
    def applyWithPropertyExpr(propertyExpr: PropertyExpr): String =
      propertyExpr.substitute(lookup, trim)
  }

  private val CycleTrackingDepthStart = 8

  /** Maximum depth of nested property references, beyond which a value is left unsubstituted */
  private[core] val MaxDepth = 256

  /** Maximum number of characters a value can expand to, beyond which it's left unsubstituted
    *
    * This is also the maximum number of characters of all the intermediate values of an expansion
    * that are kept in memory, see `ExpansionState`.
    */
  private[core] val MaxExpandedLength = 1 << 20

  /** State shared by the nested resolutions of a single top-level substitution
    *
    * Memoizes resolved references, so that chains of properties each referencing the previous one
    * several times don't take exponential time to expand. The memoized values don't depend on the
    * reference path that led to them, as a cycle aborts the whole top-level substitution.
    */
  private final class ExpansionState {
    private var memo: java.util.HashMap[String, String] = null
    private var memoLength                              = 0L

    def getOrNull(name: String): String =
      if (memo == null) null else memo.get(name)

    def put(name: String, value: String): Unit = {
      memoLength += value.length
      if (memoLength > MaxExpandedLength)
        throw new PropertyExpansionLimitException
      if (memo == null)
        memo = new java.util.HashMap[String, String]
      memo.put(name, value)
    }
  }

  private def resolvePartToString(
    part: SimplePropertyExpr,
    lookup: PropertyValueLookup,
    trim: Boolean,
    seen: List[String],
    depth: Int,
    state: ExpansionState
  ): String = part match {
    case PropertyLiteral(value)     => value
    case PropertyReference(name, _) =>
      // Skip cycle tracking below depth CycleTrackingDepthStart: no allocation, no list scan
      val isCycle = depth >= CycleTrackingDepthStart && seen.contains(name)
      val resolvedExpr =
        if (isCycle) throw new CyclicPropertyException else lookup.lookupOrNull(name)
      if (resolvedExpr == null)
        s"$${$name}"
      else
        resolvedExpr match {
          case PropertyLiteral(v) => if (trim) v.trim else v
          case _ =>
            val memoized = state.getOrNull(name)
            if (memoized != null) memoized
            else {
              if (depth >= MaxDepth)
                throw new PropertyExpansionLimitException
              val nextSeen = if (depth < CycleTrackingDepthStart) Nil else name :: seen
              val result = resolvedExpr match {
                case spe: SimplePropertyExpr =>
                  resolvePartToString(spe, lookup, trim, nextSeen, depth + 1, state)
                case Composite(ps, _) =>
                  renderSubstitutions(
                    "",
                    ps,
                    lookup,
                    trim,
                    nextSeen,
                    forceSubstitute = true,
                    depth + 1,
                    state
                  )
              }
              val result0 = if (trim) result.trim else result
              state.put(name, result0)
              result0
            }
        }
  }
  private class CyclicPropertyException
      extends RuntimeException("Cyclic property reference detected")
  private class PropertyExpansionLimitException
      extends RuntimeException("Property expansion too deep or too large")

  private def renderSubstitutions(
    raw: String,
    parts: Array[SimplePropertyExpr],
    lookup: PropertyValueLookup,
    trim: Boolean,
    seen: List[String] = Nil,
    forceSubstitute: Boolean = false,
    depth: Int = 0,
    state: ExpansionState = null
  ): String = {
    val n = parts.length

    // Probe: before allocating anything, verify at least one ref resolves.
    // Only runs at top level (!forceSubstitute), where seen=Nil, so no cycle check needed.
    val noSubst =
      if (!forceSubstitute) {
        var hasSubst = false
        var j        = 0
        while (j < n && !hasSubst) {
          parts(j) match {
            case PropertyReference(name, _) =>
              if (lookup.lookupOrNull(name) != null) hasSubst = true
            case _ =>
          }
          j += 1
        }
        !hasSubst
      }
      else false

    if (noSubst)
      raw
    else {
      val state0 = if (state == null) new ExpansionState else state
      if (n == 1)
        // Single-part fast path: no StringBuilder needed
        resolvePartToString(parts(0), lookup, trim, seen, depth, state0)
      else {
        // Single forward pass: capacity heuristic avoids resizing in the common case
        val sb = new java.lang.StringBuilder(if (raw.nonEmpty) raw.length else 16)
        var i  = 0
        while (i < n) {
          sb.append(resolvePartToString(parts(i), lookup, trim, seen, depth, state0))
          if (sb.length > MaxExpandedLength)
            throw new PropertyExpansionLimitException
          i += 1
        }
        sb.toString
      }
    }
  }

  def parse(s: String): PropertyExpr = {
    // Fast path: Check if any interpolation exists at all
    val firstTokenIdx = s.indexOf(InterpolationStartToken)

    if (firstTokenIdx == -1)
      // Return early without any allocations if no tokens are found
      PropertyLiteral(s)
    else {
      // Slow path: Interpolation exists, proceed with parsing
      val builder = Array.newBuilder[SimplePropertyExpr]

      var idx = 0

      val startLen = InterpolationStartToken.length
      val endLen   = InterpolationEndToken.length

      while (idx < s.length) {
        val startIdx = if (idx == 0) firstTokenIdx else s.indexOf(InterpolationStartToken, idx)

        if (startIdx == -1) {
          appendLiteralToArray(builder, s.substring(idx))
          idx = s.length
        }
        else {
          if (startIdx > idx)
            appendLiteralToArray(builder, s.substring(idx, startIdx))

          val endIdx = s.indexOf(InterpolationEndToken, startIdx + startLen)

          if (endIdx != -1) {
            builder += PropertyReference(
              s.substring(startIdx + startLen, endIdx),
              s.substring(startIdx, endIdx + endLen)
            )
            idx = endIdx + endLen
          }
          else {
            // Unclosed token: append start token and move on
            appendLiteralToArray(builder, InterpolationStartToken)
            idx = startIdx + startLen
          }
        }
      }

      val resultParts = builder.result()

      // Final check: If parsing resulted in only one part, don't wrap it in Composite
      resultParts.length match {
        case 0 => PropertyLiteral(s)
        case 1 => resultParts(0)
        case _ => Composite(resultParts, s)
      }
    }
  }

  private def appendLiteralToArray(
    builder: mutable.ArrayBuilder[SimplePropertyExpr],
    value: String
  ): Unit =
    if (value.nonEmpty)
      builder += PropertyLiteral(value)
}
