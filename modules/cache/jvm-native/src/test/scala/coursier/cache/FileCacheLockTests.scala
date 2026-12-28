package coursier.cache

import coursier.cache.TestUtil._
import coursier.paths.CachePath
import coursier.util.{Artifact, Sync, Task}
import utest._

import java.io.{File, FileOutputStream}
import java.nio.channels.FileChannel
import java.nio.file.{Files, StandardCopyOption, StandardOpenOption}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.concurrent.duration.DurationInt
import scala.util.Properties

/** Behavioural baseline for the locking done around downloads.
  *
  * These assert on the requests the server receives, not only on the resulting content: a lock
  * released too early, or not taken at all, yields the very same (correct) content, just downloaded
  * several times.
  */
object FileCacheLockTests extends TestSuite {

  private val content = "the artifact content, long enough to be downloaded in several chunks " * 32

  private def handler(
    slowDownload: Boolean = false,
    found: Boolean = true
  )(
    entry: RequestLog.Entry
  ): RawHttpServer.Response =
    // HEAD is served too: the watcher path does HEAD requests to get the length of the download it
    // is watching, and a 404 there would hand it a bogus length
    if (found && entry.path == "/dir/foo.jar") {
      if (slowDownload && entry.method == "GET")
        Thread.sleep(500L)
      RawHttpServer.ok(content)
    }
    else
      RawHttpServer.notFound

  private def testCache(cacheDir: os.Path): FileCache[Task] =
    FileCache[Task](cacheDir.toIO).copy(
      checksums = Nil,
      cachePolicies = Seq(CachePolicy.FetchMissing),
      // a pool of our own, so that the number of threads available doesn't depend on what else
      // runs in this JVM
      pool = Sync.fixedThreadPool(8)
    )

  private def lockOrPartFiles(cacheDir: os.Path): Seq[os.SubPath] =
    if (os.exists(cacheDir))
      os.walk(cacheDir)
        .filter(os.isFile)
        .filter(p => p.last.endsWith(".lock") || p.last.endsWith(".part"))
        .map(_.relativeTo(cacheDir).asSubPath)
    else
      Nil

  private def daemonThread(name: String)(f: => Unit): Thread = {
    val t = new Thread(name) {
      override def run(): Unit = f
    }
    t.setDaemon(true)
    t
  }

  /** Records whether the logger was told about a download it was only watching. */
  private final class WatchingLogger extends CacheLogger {
    val watched = new AtomicBoolean(false)
    override def downloadLength(
      url: String,
      totalLength: Long,
      alreadyDownloaded: Long,
      watching: Boolean
    ): Unit =
      if (watching)
        watched.set(true)
  }

  /** Takes the structure lock from outside the cache, and returns a way of releasing it. */
  private def holdStructureLock(cacheDir: os.Path): () => Unit = {
    os.makeDir.all(cacheDir)
    val out      = new FileOutputStream(new File(cacheDir.toIO, ".structure.lock"))
    val lock     = out.getChannel.lock()
    val released = new AtomicBoolean(false)
    () =>
      if (released.compareAndSet(false, true)) {
        lock.release()
        out.close()
      }
  }

  val tests = Tests {

    test("only one download for concurrent requests on the same artifact") {

      val log = new RequestLog

      RawHttpServer.withServer(log)(handler(slowDownload = true)) { baseUrl =>
        withTmpDir { dir =>

          val cache    = testCache(dir / "cache")
          val artifact = Artifact(s"$baseUrl/dir/foo.jar")

          val results = runConcurrently(4) { _ =>
            cache.file(artifact).run.unsafeRun(wrapExceptions = true)(cache.ec)
          }

          for (res <- results) {
            val f = res.fold(e => throw new Exception(e.describe), identity)
            assert(os.read(os.Path(f)) == content)
          }

          // the point of the test: the other callers waited for the download in flight rather
          // than starting one of their own
          val getCount = log.count("GET")
          if (getCount != 1)
            sys.error(s"Expected exactly one GET, got $getCount (requests: ${log.methodsAndPaths})")

          // … and that they did wait, rather than find the artifact already in cache: the HEAD
          // requests are the ones the watcher path does to report the progress of the download
          // it is watching
          assert(log.count("HEAD") > 0)

          assert(lockOrPartFiles(dir / "cache").isEmpty)
        }
      }
    }

    test("only one download for a cache reached via a symbolic link") {
      if (Properties.isWin) "disabled"
      else {
        val log = new RequestLog
        RawHttpServer.withServer(log)(handler(slowDownload = true)) { baseUrl =>
          withTmpDir { dir =>
            os.makeDir.all(dir / "cache")
            os.symlink(dir / "link", dir / "cache")
            val artifact = Artifact(s"$baseUrl/dir/foo.jar")
            val results = runConcurrently(2) { idx =>
              val cache = testCache(dir / (if (idx == 0) "cache" else "link"))
              cache.file(artifact).run.unsafeRun(wrapExceptions = true)(cache.ec)
            }
            assert(results.forall(_.isRight))
            assert(log.count("GET") == 1)
          }
        }
        ""
      }
    }

    test("watch a download owned by someone else") {

      // Simulates another process holding the lock on the artifact while downloading it: the lock
      // is taken from outside the cache, and the artifact shows up in cache a little later. The
      // cache under test must watch that download rather than start one of its own.

      val log    = new RequestLog
      val logger = new WatchingLogger

      RawHttpServer.withServer(log)(handler()) { baseUrl =>
        withTmpDir { dir =>

          val cache    = testCache(dir / "cache").copy(logger = logger)
          val url      = s"$baseUrl/dir/foo.jar"
          val artifact = Artifact(url)

          val file = cache.localFile(url)
          os.makeDir.all(os.Path(file.getParentFile))

          // a partial download, as the owner of the lock would have left it
          val part = CachePath.temporaryFile(file)
          os.write(os.Path(part), content.take(8))

          val lockFile = CachePath.lockFile(file)
          val channel = FileChannel.open(
            lockFile.toPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE
          )
          val lock = channel.tryLock()
          assert(lock != null)

          val owner = daemonThread("lock-owner") {
            // wait for the cache to watch the download, rather than for a fixed delay that a slow
            // machine can exceed before the cache even gets to the lock (it then finds the
            // artifact in cache, and watches nothing)
            val deadline = System.nanoTime() + 30.seconds.toNanos
            while (!logger.watched.get() && System.nanoTime() < deadline)
              Thread.sleep(20L)
            // the owner completes its download…
            val tmp = new File(file.getParentFile, "owner-tmp")
            Files.write(tmp.toPath, content.getBytes("UTF-8"))
            Files.move(tmp.toPath, file.toPath, StandardCopyOption.ATOMIC_MOVE)
            Files.deleteIfExists(part.toPath)
            // … and releases the lock
            lock.release()
            channel.close()
            Files.deleteIfExists(lockFile.toPath)
          }
          owner.start()

          val res = cache.file(artifact).run.unsafeRun(wrapExceptions = true)(cache.ec)
          owner.join()

          val f = res.fold(e => throw new Exception(e.describe), identity)
          assert(os.read(os.Path(f)) == content)

          // no download of our own - only the HEAD requests the watcher path does to report the
          // progress of the download it is watching
          if (log.count("GET") != 0)
            sys.error(s"Expected no GET, got ${log.methodsAndPaths}")
          assert(log.count("HEAD") > 0)
          assert(logger.watched.get())
        }
      }
    }

    test("lock file cleanup") {

      def check(found: Boolean, expectSuccess: Boolean): Unit =
        RawHttpServer.withServer(new RequestLog)(handler(found = found)) { baseUrl =>
          withTmpDir { dir =>
            val cache = testCache(dir / "cache")
            val res = cache
              .file(Artifact(s"$baseUrl/dir/foo.jar")).run
              .unsafeRun(wrapExceptions = true)(cache.ec)
            assert(res.isRight == expectSuccess)
            val leftOver = lockOrPartFiles(dir / "cache")
            if (leftOver.nonEmpty)
              sys.error(s"Left over lock / part files: $leftOver")
          }
        }

      test("after a successful download") {
        check(found = true, expectSuccess = true)
      }
      test("after a failed download") {
        check(found = false, expectSuccess = false)
      }
    }

    test("a lock file deleted by its former owner isn't used") {

      // A owns the lock, and B waits for it. A then deletes the lock file and releases the lock,
      // which B gets. C comes last, and must not get a lock of its own on a new lock file.

      withTmpDir { dir =>
        val cacheDir = (dir / "cache").toIO
        val file     = new File(cacheDir, "dir/foo.jar")

        def await(latch: CountDownLatch): Unit =
          if (!latch.await(30L, TimeUnit.SECONDS))
            sys.error("Timeout")

        val aOwns    = new CountDownLatch(1)
        val bWaits   = new CountDownLatch(1)
        val bOwns    = new CountDownLatch(1)
        val cWaits   = new CountDownLatch(1)
        val owners   = new AtomicInteger
        val overlaps = new AtomicInteger

        def owning(f: => Unit): Unit = {
          if (owners.incrementAndGet() > 1)
            overlaps.incrementAndGet()
          try f
          finally owners.decrementAndGet()
        }
        def waiting(latch: CountDownLatch): Option[Unit] = {
          latch.countDown()
          Thread.sleep(10L)
          None
        }

        runConcurrently(3) {
          case 0 =>
            CacheLocks.withLockOr(cacheDir, file)(
              owning {
                aOwns.countDown()
                await(bWaits)
              },
              None
            )
          case 1 =>
            await(aOwns)
            CacheLocks.withLockOr(cacheDir, file)(
              owning {
                bOwns.countDown()
                // released early if C wrongly gets the lock too
                await(cWaits)
              },
              waiting(bWaits)
            )
          case 2 =>
            await(bOwns)
            CacheLocks.withLockOr(cacheDir, file)(
              owning(cWaits.countDown()),
              waiting(cWaits)
            )
        }

        assert(overlaps.get() == 0)
        assert(lockOrPartFiles(dir / "cache").isEmpty)
      }
    }

    test("an interrupted thread can take and release locks") {
      withTmpDir { dir =>
        val cacheDir = (dir / "cache").toIO
        val file     = new File(cacheDir, "dir/foo.jar")
        val res = CacheLocks.withLockOr(cacheDir, file)(
          {
            Thread.currentThread().interrupt()
            2
          },
          None
        )
        // also clears the interrupted status
        assert(Thread.interrupted())
        assert(res == 2)
        assert(lockOrPartFiles(dir / "cache").isEmpty)
      }
    }

    test("structure lock") {

      test("retries while the lock is held") {
        withTmpDir { dir =>
          val cacheDir = dir / "cache"
          val release  = holdStructureLock(cacheDir)
          try {
            val holder = daemonThread("structure-lock-holder") {
              Thread.sleep(20L)
              release()
            }
            holder.start()
            val start     = System.nanoTime()
            val res       = CacheLocks.withStructureLock(cacheDir.toIO)("ok")
            val elapsedMs = (System.nanoTime() - start) / 1000000L
            holder.join()
            assert(res == "ok")
            // the lock was held when the call started, so the first attempt cannot have
            // succeeded - at least one retry delay was waited out
            assert(elapsedMs >= 10L)
          }
          finally release()
        }
      }

      test("gives up after too many attempts") {
        withTmpDir { dir =>
          val cacheDir = dir / "cache"
          val release  = holdStructureLock(cacheDir)
          try {
            val ran = new AtomicBoolean(false)
            val exOpt =
              try {
                CacheLocks.withStructureLock(cacheDir.toIO) {
                  ran.set(true)
                }
                None
              }
              catch {
                case e: Exception => Some(e)
              }
            assert(!ran.get())
            exOpt match {
              case Some(ex) =>
                assert(ex.getClass.getName.contains("StructureLock"))
              case None =>
                sys.error("Expected the structure lock to give up, it succeeded instead")
            }
          }
          finally release()
        }
      }
    }
  }
}
