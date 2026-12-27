package coursier.util

import java.util.concurrent.{ConcurrentHashMap, ConcurrentMap}

/** Unlike the JVM caches, whose entries are weakly or softly referenced, these never drop their
  * entries: there's no equivalent of ConcurrentReferenceHashMap (a Java library) on Scala Native,
  * whose binaries are mostly short-lived processes.
  */
private[coursier] object Cache {
  def createCache[T >: Null](): ConcurrentMap[T, T] =
    new ConcurrentHashMap[T, T]
  def cacheMethod[T >: Null](instanceCache: ConcurrentMap[T, T])(t: T): T = {
    val previous = instanceCache.putIfAbsent(t, t)
    if (previous == null) t else previous
  }
  def createMemoCache[K >: Null, V >: Null](): ConcurrentMap[K, V] =
    new ConcurrentHashMap[K, V]
  def memoizeMethod[K >: Null, V >: Null](memoCache: ConcurrentMap[K, V])(key: K)(f: K => V): V = {
    val cached = memoCache.get(key)
    if (cached == null) {
      val computed = f(key)
      val previous = memoCache.putIfAbsent(key, computed)
      if (previous == null) computed else previous
    }
    else
      cached
  }
}
