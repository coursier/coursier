package coursier.cache.internal

import java.io.{Serializable => _, _}
import java.net.MalformedURLException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{
  AccessDeniedException,
  AtomicMoveNotSupportedException,
  Files,
  StandardCopyOption
}
import java.time.{Clock, Duration => JDuration, Instant}
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit.{MILLISECONDS, SECONDS}
import java.util.concurrent.ExecutorService
import java.util.zip.GZIPInputStream

import coursier.cache._
import coursier.cache.net.{
  HostnameVerifier,
  HttpURLConnection,
  SSLException,
  SSLSocketFactory,
  URLConnection
}
import coursier.core.Authentication
import coursier.credentials.DirectCredentials
import coursier.paths.{CachePath, Util}
import coursier.util.{Artifact, EitherT, Sync, WebPage}
import coursier.util.Monad.ops._
import dataclass.{data, since}

import scala.annotation.tailrec
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.Try
import scala.util.Properties
import scala.util.control.NonFatal

// format: off
@data(deprecatedSetters = true, deprecatedSettersMessage = "Use copy instead", deprecatedSettersSince = "2.1.25") case class Downloader[F[_]](
  artifact: Artifact,
  cachePolicy: CachePolicy,
  location: File,
  actualChecksums: Seq[String],
  allCredentials: F[Seq[DirectCredentials]],
  logger: CacheLogger = CacheLogger.nop,
  pool: ExecutorService = CacheDefaults.pool,
  ttl: Option[Duration] = CacheDefaults.ttl,
  localArtifactsShouldBeCached: Boolean = false,
  followHttpToHttpsRedirections: Boolean = true,
  followHttpsToHttpRedirections: Boolean = false,
  maxRedirections: Option[Int] = CacheDefaults.maxRedirections,
  @deprecated("Unused, use retryCount instead", "2.1.11")
    sslRetry: Int = CacheDefaults.retryCount,
  sslSocketFactoryOpt: Option[SSLSocketFactory] = None,
  hostnameVerifierOpt: Option[HostnameVerifier] = None,
  bufferSize: Int = CacheDefaults.bufferSize,
  @since
    classLoaders: Seq[ClassLoader] = Nil,
  @since
    clock: Clock = Clock.systemDefaultZone(),
  @since
    retryCount: Int = CacheDefaults.retryCount,
  @since
    retryBackoffInitialDelay: FiniteDuration = CacheDefaults.retryBackoffInitialDelay,
  @since
    retryBackoffMultiplier: Double = CacheDefaults.retryBackoffMultiplier,
  @since
    retryBackoffMaxDelay: Option[FiniteDuration] = CacheDefaults.retryBackoffMaxDelay,
    retryPollMaxDelay: Option[FiniteDuration] = CacheDefaults.retryPollMaxDelay,
    connectTimeout: Option[FiniteDuration] = CacheDefaults.connectTimeout,
    readTimeout: Option[FiniteDuration] = CacheDefaults.readTimeout,
  @since
    userAgentOpt: Option[String] = None,
    hostThrottle: HostThrottle = CacheDefaults.hostThrottle,
    maxThrottleWait: Option[FiniteDuration] = CacheDefaults.maxThrottleWait,
  @since
    authRealmOpt: Option[String] = None,
    rejectNonAuthoritativeResponses: Boolean = false,
  @since
    httpRetryBackoffInitialDelay: FiniteDuration = CacheDefaults.httpRetryBackoffInitialDelay,
    httpRetryBackoffMaxDelay: Option[FiniteDuration] = CacheDefaults.httpRetryBackoffMaxDelay
)(implicit
  S: Sync[F]
) {
  // format: on

  private val retry =
    Retry(
      retryCount,
      retryBackoffInitialDelay,
      retryBackoffMultiplier,
      retryBackoffMaxDelay,
      retryPollMaxDelay,
      maxThrottleWait,
      httpRetryBackoffInitialDelay,
      httpRetryBackoffMaxDelay
    )

  /** Binary compatibility stub, not meant to be called from source
    *
    * The default of `copy`'s implicit parameter list, as coursier 2.1.25 compiled it: code built
    * against that version calls it, then the `copy` overload with the same fields, when it calls
    * `copy` without an implicit `Sync` in scope. Its index moves with every field added, and the
    * compiler only generates the current one, so the former ones have to be kept by hand, with the
    * fields of their time.
    */
  // format: off
  private[cache] def copy$default$31(
    artifact: Artifact,
    cachePolicy: CachePolicy,
    location: File,
    actualChecksums: Seq[String],
    allCredentials: F[Seq[DirectCredentials]],
    logger: CacheLogger,
    pool: ExecutorService,
    ttl: Option[Duration],
    localArtifactsShouldBeCached: Boolean,
    followHttpToHttpsRedirections: Boolean,
    followHttpsToHttpRedirections: Boolean,
    maxRedirections: Option[Int],
    sslRetry: Int,
    sslSocketFactoryOpt: Option[SSLSocketFactory],
    hostnameVerifierOpt: Option[HostnameVerifier],
    bufferSize: Int,
    classLoaders: Seq[ClassLoader],
    clock: Clock,
    retryCount: Int,
    retryBackoffInitialDelay: FiniteDuration,
    retryBackoffMultiplier: Double,
    retryBackoffMaxDelay: Option[FiniteDuration],
    retryPollMaxDelay: Option[FiniteDuration],
    connectTimeout: Option[FiniteDuration],
    readTimeout: Option[FiniteDuration],
    userAgentOpt: Option[String],
    hostThrottle: HostThrottle,
    maxThrottleWait: Option[FiniteDuration],
    authRealmOpt: Option[String],
    rejectNonAuthoritativeResponses: Boolean
  ): Sync[F] = S
  // format: on

  private def blockingIO[T](f: => T): F[T] =
    S.schedule(pool)(f)
  private def blockingIOE[T](f: => Either[ArtifactError, T]): EitherT[F, ArtifactError, T] =
    EitherT(S.schedule(pool)(f))

  private def localFile(url: String, user: Option[String]): File =
    FileCache.localFile0(url, location, user, localArtifactsShouldBeCached)

  // Reference file - if it exists, and we get not found errors on some URLs, we assume
  // we can keep track of these missing, and not try to get them again later.
  private lazy val referenceFileOpt = artifact.extra.get("metadata").map { a =>
    localFile(a.url, a.authentication.flatMap(_.userOpt))
  }

  private val cacheErrors = artifact.changing ||
    artifact.extra.contains("cache-errors")

  /** The `User-Agent` our requests are sent with, which a rate-limited host throttles */
  private def effectiveUserAgent: String =
    userAgentOpt.getOrElse(CacheUrl.defaultUserAgent)

  private def cacheErrors0: Boolean = cacheErrors || referenceFileOpt.exists(_.exists())

  private object Blocking {

    def fileLastModified(file: File): Either[ArtifactError, Option[Long]] =
      Right(Some(file.lastModified()).filter(_ > 0L))

    def urlLastModified(
      url: String,
      currentLastModifiedOpt: Option[Long], // for the logger
      logger: CacheLogger,
      allCredentials0: Seq[DirectCredentials]
    ): Either[ArtifactError, Option[Long]] = {
      val connectionMark = hostThrottle.connectionMark(url)
      try
        retry.retryOpt0 {
          urlLastModifiedOnce(url, currentLastModifiedOpt, logger, allCredentials0) match {
            case Left(e: ArtifactError.RetryableHttpError) =>
              // throw the exception, so that Retry catches it and can make other attempts
              throw e
            case other => Some(other)
          }
        } {
          case _: java.net.SocketTimeoutException  => Retry.Failed(None)
          case _: ArtifactError.RetryableHttpError => Downloader.throttleOutcome(hostThrottle, url)
        }
      catch {
        case ex: ArtifactError =>
          if (Downloader.throwExceptions)
            throw ex
          Left(ex)
        case NonFatal(e) =>
          Downloader.recordConnectFailure(hostThrottle, url, connectionMark, e)
          val ex = new ArtifactError.DownloadError(
            s"Caught $e${Option(e.getMessage).fold("")(" (" + _ + ")")} while getting last modified time of $url",
            Some(e)
          )
          if (Downloader.throwExceptions)
            throw ex
          Left(ex)
      }
    }

    private def urlLastModifiedOnce(
      url: String,
      currentLastModifiedOpt: Option[Long], // for the logger
      logger: CacheLogger,
      allCredentials0: Seq[DirectCredentials]
    ): Either[ArtifactError, Option[Long]] =
      hostThrottle.unreachable(url) match {
        case Some(left) => Left(Downloader.unreachable(url, left))
        case None =>
          hostThrottle.holdOff(url) match {
            case HostThrottle.Clear =>
              urlLastModifiedOnce0(url, currentLastModifiedOpt, logger, allCredentials0)
            case HostThrottle.Wait(left) => Left(Downloader.heldOff(url, left, effectiveUserAgent))
            case HostThrottle.TooLong(left) =>
              Left(Downloader.heldOff(url, left, effectiveUserAgent))
          }
      }

    private def urlLastModifiedOnce0(
      url: String,
      currentLastModifiedOpt: Option[Long], // for the logger
      logger: CacheLogger,
      allCredentials0: Seq[DirectCredentials]
    ): Either[ArtifactError, Option[Long]] = {
      var conn: URLConnection = null

      try {
        conn = ConnectionBuilder(url)
          .copy(
            authentication = artifact.authentication,
            followHttpToHttpsRedirections = followHttpToHttpsRedirections,
            followHttpsToHttpRedirections = followHttpsToHttpRedirections,
            autoCredentials = allCredentials0,
            sslSocketFactoryOpt = sslSocketFactoryOpt,
            hostnameVerifierOpt = hostnameVerifierOpt,
            authRealmOpt = authRealmOpt,
            method = "HEAD",
            maxRedirectionsOpt = maxRedirections,
            classLoaders = classLoaders,
            connectTimeout = connectTimeout,
            readTimeout = readTimeout,
            userAgentOpt = userAgentOpt
          )
          .connection()

        conn match {
          case c: HttpURLConnection =>
            logger.checkingUpdates(url, currentLastModifiedOpt)

            var success = false
            try
              // Without this, a rate-limited HEAD looks just like a response carrying no
              // last modified time, and the caller (which cannot tell the file is still current)
              // downloads the file again - more requests against a server already asking us to
              // slow down.
              if (CacheUrl.responseCode(c).contains(Downloader.tooManyRequestsResponseCode)) {
                val retryAfterOpt = Downloader.retryAfter(c, clock)
                Downloader.rateLimited(hostThrottle, logger, url, retryAfterOpt)
                Left(
                  new ArtifactError.RetryableHttpError(
                    url,
                    Downloader.tooManyRequestsResponseCode,
                    retryAfterOpt,
                    Some(effectiveUserAgent)
                  )
                )
              }
              else {
                hostThrottle.succeeded(url)

                val res = Downloader.lastModified(c)

                success = true
                logger.checkingUpdatesResult(url, currentLastModifiedOpt, res)

                Right(res)
              }
            finally if (!success)
                logger.checkingUpdatesResult(url, currentLastModifiedOpt, None)

          case other =>
            Left(
              new ArtifactError.DownloadError(
                s"Cannot do HEAD request with connection $other ($url)",
                None
              )
            )
        }
      }
      finally if (conn != null)
          CacheUrl.closeConn(conn)
    }

    def lastCheck(file: File): Option[Long] =
      for {
        f <- Some(ttlFile(file))
        if f.exists()
        ts = f.lastModified()
        if ts > 0L
      } yield ts

    def doTouchCheckFile(file: File, url: String, updateLinks: Boolean): Unit = {
      val ts = clock.millis()
      val f  = ttlFile(file)
      if (Files.isSymbolicLink(f.toPath) || !f.exists())
        FileUtil.writeNoFollow(f.toPath, Array.emptyByteArray)
      f.setLastModified(ts)

      if (updateLinks && file.getName == ".directory") {
        val linkFile = FileCache.auxiliaryFile(file, "links")

        val succeeded =
          try {
            val content =
              WebPage.listElements(
                url,
                new String(
                  retry.retry {
                    Files.readAllBytes(file.toPath)
                  } {
                    case _: AccessDeniedException if Properties.isWin =>
                  },
                  UTF_8
                )
              ).mkString("\n")

            FileUtil.writeNoFollow(linkFile.toPath, content.getBytes(UTF_8))
            true
          }
          catch {
            case NonFatal(_) =>
              false
          }

        if (!succeeded)
          Files.deleteIfExists(linkFile.toPath)
      }
    }

    def doDownload(
      file: File,
      url: String,
      keepHeaderChecksums: Boolean,
      allCredentials0: Seq[DirectCredentials],
      tmp: File
    ): Either[ArtifactError, Unit] =
      // This host already told another download to slow down. Sending it a request it would only
      // reject is one more for its limiter to count, so we sit out the pause it asked for too,
      // rather than each thread having to discover the limit for itself.
      hostThrottle.unreachable(url) match {
        case Some(left) => Left(Downloader.unreachable(url, left))
        case None =>
          hostThrottle.holdOff(url) match {
            case HostThrottle.Clear =>
              doDownload0(file, url, keepHeaderChecksums, allCredentials0, tmp)
            case HostThrottle.Wait(left) => Left(Downloader.heldOff(url, left, effectiveUserAgent))
            case HostThrottle.TooLong(left) =>
              Left(Downloader.heldOff(url, left, effectiveUserAgent))
          }
      }

    private def doDownload0(
      file: File,
      url: String,
      keepHeaderChecksums: Boolean,
      allCredentials0: Seq[DirectCredentials],
      tmp: File
    ): Either[ArtifactError, Unit] = {

      // we hold the lock of file here: a symbolic link at tmp can only have been planted by
      // someone else, don't resume a download from (nor write to) what it points to
      Util.deleteIfSymbolicLink(tmp.toPath)
      val alreadyDownloaded = tmp.length()

      var conn: URLConnection = null

      val authenticationOpt =
        artifact.authentication match {
          case Some(auth) if auth.userOnly =>
            auth.userOpt match {
              case Some(user) =>
                allCredentials0
                  .find(_.matches(url, user))
                  .map(_.authentication)
                  .orElse(artifact.authentication) // Default to None instead?
              case None =>
                artifact.authentication // Default to None instead?
            }
          case _ =>
            artifact.authentication
        }

      try {
        val (conn0, partialDownload) = ConnectionBuilder(url)
          .copy(
            authentication = authenticationOpt,
            alreadyDownloaded = alreadyDownloaded,
            followHttpToHttpsRedirections = followHttpToHttpsRedirections,
            followHttpsToHttpRedirections = followHttpsToHttpRedirections,
            autoCredentials = allCredentials0.filter(_.matchHost), // just in case
            sslSocketFactoryOpt = sslSocketFactoryOpt,
            hostnameVerifierOpt = hostnameVerifierOpt,
            authRealmOpt = authRealmOpt,
            method = "GET",
            maxRedirectionsOpt = maxRedirections,
            classLoaders = classLoaders,
            connectTimeout = connectTimeout,
            readTimeout = readTimeout,
            userAgentOpt = userAgentOpt
          )
          .connectionMaybePartial()
        conn = conn0

        val respCodeOpt = CacheUrl.responseCode(conn)

        val retryAfterOpt =
          if (respCodeOpt.contains(Downloader.tooManyRequestsResponseCode)) {
            val retryAfterOpt0 = Downloader.retryAfter(conn, clock)
            // the limit is on us as a client, not on this artifact, so the pause is the whole
            // host's - the other threads are talking to the same server
            Downloader.rateLimited(hostThrottle, logger, url, retryAfterOpt0)
            retryAfterOpt0
          }
          else {
            // it is answering us normally again, whatever it is answering
            hostThrottle.succeeded(url)
            None
          }

        if (respCodeOpt.contains(404))
          Left(new ArtifactError.NotFound(url, permanent = Some(true)))
        else if (respCodeOpt.contains(403))
          Left(new ArtifactError.Forbidden(url))
        else if (respCodeOpt.contains(401))
          Left(new ArtifactError.Unauthorized(url, realm = CacheUrl.realm(conn)))
        else if (rejectNonAuthoritativeResponses && respCodeOpt.contains(203))
          Left(new ArtifactError.NonAuthoritative(url))
        else if (respCodeOpt.contains(Downloader.tooManyRequestsResponseCode))
          Left(
            new ArtifactError.RetryableHttpError(
              url,
              respCodeOpt.get,
              retryAfterOpt,
              Some(effectiveUserAgent)
            )
          )
        else if (respCodeOpt.contains(Downloader.requestTimeoutResponseCode))
          Left(new ArtifactError.RequestTimeout(url, Downloader.retryAfter(conn, clock)))
        else if (respCodeOpt.exists(c => c / 100 == 5))
          // only retried for the codes in CacheUrl.retryableResponseCodes, see downloading below
          Left(
            new ArtifactError.InternalServerError(
              url,
              respCodeOpt.get,
              Downloader.retryAfter(conn, clock)
            )
          )
        else if (partialDownload && Downloader.isGzipEncoded(conn)) {
          // The range we asked for is a range of the gzip-encoded body, but tmp holds decoded
          // bytes: its length isn't an offset in the encoded body, and what we got can't be
          // appended to it. Start over (tmp is now empty, so no Range is sent this time).
          CacheUrl.closeConn(conn)
          conn = null
          Files.deleteIfExists(tmp.toPath)
          doDownload0(file, url, keepHeaderChecksums, allCredentials0, tmp)
        }
        else {
          // the length of a gzip-encoded body isn't the one of what we write
          val lenOpt = Option(conn.getContentLengthLong)
            .filter(_ >= 0L)
            .filter(_ => !Downloader.isGzipEncoded(conn))
          for (len0 <- lenOpt) {
            val previouslyDownloaded = if (partialDownload) alreadyDownloaded else 0L
            logger.downloadLength(
              url,
              len0 + previouslyDownloaded,
              previouslyDownloaded,
              watching = false
            )
          }

          val auxiliaryData: Map[String, Array[Byte]] =
            conn match {
              case conn0: HttpURLConnection if keepHeaderChecksums =>
                def entries = for {
                  c   <- Downloader.checksumHeader.iterator
                  str <- Option(conn0.getHeaderField(s"X-Checksum-$c")).iterator
                } yield (c, str.getBytes(UTF_8))
                entries.toMap
              case _ => Map()
            }

          val lastModifiedOpt = Downloader.lastModified(conn)

          // readFullyTo already reads in `bufferSize` chunks directly. Wrapping in a
          // BufferedInputStream is redundant here - and on Scala Native, BufferedInputStream
          // retries short reads in a loop without checking `available()`, dropping the bytes
          // already copied into the buffer if the next read throws on a truncated response.
          val in =
            if (Downloader.isGzipEncoded(conn))
              new GZIPInputStream(conn.getInputStream, bufferSize)
            else
              conn.getInputStream

          val tmp0    = tmp.toPath
          val lenFile = tmp0.getParent.resolve(tmp0.getFileName.toString + ".length")
          val result =
            try {
              val out = CacheLocks.withStructureLock(location) {
                Util.createDirectories(tmp0.getParent)
                for (len0 <- lenOpt) {
                  val lenBytes = ByteBuffer.allocate(8).putLong(len0).array()
                  val tmpLen = Files.createTempFile(
                    lenFile.getParent,
                    lenFile.getFileName.toString.stripSuffix(".length"),
                    ".length"
                  )
                  Files.write(tmpLen, lenBytes)
                  try Files.move(tmpLen, lenFile, StandardCopyOption.ATOMIC_MOVE)
                  catch {
                    case _: AtomicMoveNotSupportedException =>
                      Files.move(tmpLen, lenFile)
                  }
                }
                FileUtil.newOutputStreamNoFollow(tmp.toPath, append = partialDownload)
              }
              val offset         = if (partialDownload) alreadyDownloaded else 0L
              val expectedLenOpt = lenOpt.filter(_ => !Downloader.isChunked(conn))
              // When a connection is closed before the end of a fixed-length body, the JVM's
              // HttpURLConnection reports a regular end of stream, so that's for us to notice,
              // while the HTTP stacks used on Scala Native report an error. What we got stays in
              // tmp, for the next attempt to resume from.
              val total =
                try Downloader.readFullyTo(in, out, logger, url, offset, bufferSize)
                catch {
                  case e: IOException
                      if expectedLenOpt.nonEmpty &&
                      Option(e.getMessage).exists(_.startsWith("Premature EOF")) =>
                    tmp.length()
                }
                finally out.close()
              for (len0 <- expectedLenOpt if total - offset < len0)
                throw new Downloader.IncompleteResponseException(total - offset, len0)
            }
            finally {
              in.close()
              for (len0 <- lenOpt)
                Files.deleteIfExists(lenFile)
            }

          FileCache.clearAuxiliaryFiles(file)

          for ((key, data) <- auxiliaryData) {
            val dest    = FileCache.auxiliaryFile(file, key)
            val tmpDest = CachePath.temporaryFile(dest)
            Util.createDirectories(tmpDest.toPath.getParent)
            FileUtil.writeNoFollow(tmpDest.toPath, data)
            for (lastModified <- lastModifiedOpt)
              tmpDest.setLastModified(lastModified)
            Util.createDirectories(dest.toPath.getParent)
            Files.move(tmpDest.toPath, dest.toPath, StandardCopyOption.ATOMIC_MOVE)
          }

          CacheLocks.withStructureLock(location) {
            Util.createDirectories(file.toPath.getParent)
            Files.move(tmp.toPath, file.toPath, StandardCopyOption.ATOMIC_MOVE)
          }

          for (lastModified <- lastModifiedOpt)
            file.setLastModified(lastModified)

          Blocking.doTouchCheckFile(file, url, updateLinks = true)

          Right(result)
        }
      }
      finally if (conn != null)
          CacheUrl.closeConn(conn)
    }

    def checkDownload(
      file: File,
      url: String,
      allCredentials0: Seq[DirectCredentials],
      tmp: File,
      // holds the length across the calls that watch a single download: kept per download rather
      // than per call, so that watching doesn't send a HEAD request for every 20 ms it waits
      watchedLength: Downloader.WatchedLength
    ): Option[Either[ArtifactError, Unit]] = {

      // Only for the progress display: a host found unreachable is not sent this request, which
      // would wait out a connect timeout just to show a length. Nothing is kept either, so that
      // the length is asked for again once the host can be tried.
      def lengthOnce(): Option[Long] =
        if (hostThrottle.unreachable(url).isDefined) watchedLength.get
        else watchedLength.getOrElseUpdate {
          Downloader.contentLength(
            url,
            artifact.authentication,
            followHttpToHttpsRedirections,
            followHttpsToHttpRedirections,
            allCredentials0,
            sslSocketFactoryOpt,
            hostnameVerifierOpt,
            authRealmOpt,
            logger,
            maxRedirections,
            connectTimeout,
            readTimeout,
            userAgentOpt
          ).toOption.flatten
        }

      def progress(currentLen: Long): Unit =
        if (watchedLength.isEmpty)
          for (len <- lengthOnce())
            logger.downloadLength(url, len, currentLen, watching = true)
        else
          logger.downloadProgress(url, currentLen)

      def done(): Unit =
        if (watchedLength.isEmpty)
          for (len <- lengthOnce())
            logger.downloadLength(url, len, len, watching = true)
        else
          for (len <- watchedLength.get)
            logger.downloadProgress(url, len)

      if (file.exists()) {
        done()
        val res = watchedLength.get match {
          case None =>
            Right(())
          case Some(len) =>
            val fileLen = file.length()
            if (len == fileLen)
              Right(())
            else
              Left(new ArtifactError.WrongLength(fileLen, len, file.getAbsolutePath))
        }
        Some(res)
      }
      else {
        // yes, Thread.sleep. 'tis our thread pool anyway.
        // (And the various resources make it not straightforward to switch to a more Task-based internal API here.)
        Thread.sleep(20L)

        val currentLen = tmp.length()

        if (currentLen == 0L && file.exists()) { // check again if file exists in case it was created in the mean time
          done()
          Some(Right(()))
        }
        else {
          progress(currentLen)
          None
        }
      }
    }

    def remote(
      file: File,
      url: String,
      keepHeaderChecksums: Boolean,
      allCredentials0: Seq[DirectCredentials],
      proceed: () => Boolean
    ): Either[ArtifactError, Unit] = {

      val tmp = CachePath.temporaryFile(file)

      logger.downloadingArtifact(url, artifact)

      var success       = false
      val watchedLength = new Downloader.WatchedLength

      try {
        val res = Downloader.downloading(url, file, retry, hostThrottle, logger)(
          CacheLocks.withLockOr(location, file, retry)(
            if (proceed())
              doDownload(file, url, keepHeaderChecksums, allCredentials0, tmp)
            else
              Right(()),
            checkDownload(file, url, allCredentials0, tmp, watchedLength)
          ),
          checkDownload(file, url, allCredentials0, tmp, watchedLength)
        )
        success = res.isRight
        res
      }
      finally logger.downloadedArtifact(url, success = success)
    }

  }

  private def urlLastModified(
    url: String,
    currentLastModifiedOpt: Option[Long],
    logger: CacheLogger
  ): F[Either[ArtifactError, Option[Long]]] =
    allCredentials.flatMap { allCredentials0 =>
      blockingIO {
        Blocking.urlLastModified(url, currentLastModifiedOpt, logger, allCredentials0)
      }
    }

  private def ttlFile(file: File): File =
    new File(file.getParent, s".${file.getName}.checked")

  private def checkNeeded(file: File) = ttl match {
    case None                       => S.point(true)
    case Some(ttl) if !ttl.isFinite => S.point(false)
    case Some(ttl) =>
      blockingIO {
        Blocking.lastCheck(file).fold(true) { ts =>
          val now = clock.millis()
          now > ts + ttl.toMillis
        }
      }
  }

  private def checkNeededBlocking(file: File) = ttl match {
    case None                       => true
    case Some(ttl) if !ttl.isFinite => false
    case Some(ttl) =>
      Blocking.lastCheck(file).fold(true) { ts =>
        val now = clock.millis()
        now > ts + ttl.toMillis
      }
  }

  private def checkSideArtifact: EitherT[F, ArtifactError, Unit] =
    artifact.extra.get("check") match {
      case None => EitherT.point(())
      case Some(toCheck) =>
        blockingIOE {
          val toCheckFile    = localFile(toCheck.url, toCheck.authentication.flatMap(_.userOpt))
          val toCheckErrFile = errFile(toCheckFile).toPath
          if (Files.exists(toCheckFile.toPath) || Files.exists(toCheckErrFile))
            Right(())
          else
            Left(new ArtifactError.MissingOtherArtifactCheck(artifact, toCheck))
        }
    }

  private def shouldDownload(
    file: File,
    url: String,
    checkRemote: Boolean
  ): EitherT[F, ArtifactError, Boolean] = {

    def checkErrFile: Either[ArtifactError, Unit] = {
      val errFile0 = errFile(file)

      // Not-found errors are only remembered for the TTL, even when a reference file is in cache:
      // past it, the server is asked again, so that a transient or spoofed 404 doesn't hide a file
      // for good
      def errFileValid: Boolean = {
        val ts  = errFile0.lastModified()
        val now = clock.millis()
        ts > 0L && (ttl.exists(!_.isFinite) || now < ts + ttl.fold(0L)(_.toMillis))
      }

      if (referenceFileOpt.exists(_.exists()) && errFile0.exists() && errFileValid)
        Left(new ArtifactError.NotFound(url, Some(true)))
      else if (cacheErrors && errFile0.exists() && errFileValid)
        Left(new ArtifactError.NotFound(url))
      else
        Right(())
    }

    def doCheckRemote = for {
      fileLastModOpt <- blockingIOE(Blocking.fileLastModified(file))
      urlLastModOpt  <- EitherT(urlLastModified(url, fileLastModOpt, logger))
    } yield {
      val fromDatesOpt = for {
        fileLastMod <- fileLastModOpt
        urlLastMod  <- urlLastModOpt
      } yield fileLastMod < urlLastMod

      fromDatesOpt.getOrElse(true)
    }

    def checkShouldDownload: F[Either[ArtifactError, Boolean]] =
      blockingIO(file.exists()).flatMap {
        case false => S.point(Right(true))
        case true =>
          checkNeeded(file).flatMap {
            case false => S.point(Right(false))
            case true =>
              if (checkRemote)
                doCheckRemote.run.flatMap {
                  case Right(false) =>
                    blockingIO {
                      Blocking.doTouchCheckFile(file, url, updateLinks = false)
                      Right(false)
                    }
                  case other => S.point(other)
                }
              else
                S.point(Right(true))
          }
      }

    for {
      _   <- blockingIOE(checkErrFile)
      _   <- checkSideArtifact
      res <- EitherT(checkShouldDownload)
    } yield res
  }

  private def shouldDownloadSecondCheckBlocking(file: File): Boolean =
    !file.exists() || checkNeededBlocking(file)

  private def remote(
    file: File,
    url: String,
    keepHeaderChecksums: Boolean,
    proceed: () => Boolean
  ): F[Either[ArtifactError, Unit]] =
    allCredentials.flatMap { allCredentials0 =>
      blockingIO(Blocking.remote(file, url, keepHeaderChecksums, allCredentials0, proceed))
    }

  private def errFile(file: File) = new File(file.getParentFile, "." + file.getName + ".error")

  private def isIOException(t: Throwable): Boolean =
    t match {
      case _: IOException => true
      case _              => false
    }

  private def remoteKeepErrors(
    file: File,
    url: String,
    keepHeaderChecksums: Boolean,
    proceed: () => Boolean
  ): F[Either[ArtifactError, Unit]] = {

    val errFile0 = errFile(file)

    def createErrFileBlocking() =
      if (cacheErrors0) {
        val p = errFile0.toPath
        Util.createDirectories(p.getParent)
        FileUtil.writeNoFollow(p, Array.emptyByteArray)
        // stamped from the clock, as the TTL of the error is checked against it
        errFile0.setLastModified(clock.millis())
      }

    def deleteErrFileBlocking() =
      if (errFile0.exists())
        errFile0.delete()

    remote(file, url, keepHeaderChecksums, proceed).flatMap { e =>
      blockingIO {
        e match {
          case err @ Left(nf: ArtifactError.NotFound) if nf.permanent.contains(true) =>
            createErrFileBlocking()
            err: Either[ArtifactError, Unit]
          case err @ Left(err0: ArtifactError.DownloadError) if isIOException(err0.getCause) =>
            if (referenceFileOpt.exists(_.exists()) && errFile0.exists())
              // We got a download error, but we also got a not-found error
              // in the past. We assume the download error is transient
              // (user is offline for example), and return the cached
              // not-found error.
              Left(new ArtifactError.NotFound(url, permanent = Some(true), causeOpt = Some(err0)))
            else {
              deleteErrFileBlocking()
              err: Either[ArtifactError, Unit]
            }
          case other =>
            deleteErrFileBlocking()
            other
        }
      }
    }
  }

  private def checkFileExistsBlocking(
    file: File,
    url: String
  ): Boolean =
    file.exists() && {
      logger.foundLocally(url)
      true
    }

  private def checkFileExists(
    file: File,
    url: String,
    log: Boolean = true // ignored???
  ): F[Either[ArtifactError, Unit]] =
    blockingIO {
      if (checkFileExistsBlocking(file, url))
        Right(())
      else
        Left(new ArtifactError.NotFound(file.toString))
    }

  private val actualCachePolicy: CachePolicy.Mixed = cachePolicy.acceptChanging match {
    case CachePolicy.UpdateChanging if !artifact.changing =>
      CachePolicy.FetchMissing
    case CachePolicy.LocalUpdateChanging | CachePolicy.LocalOnlyIfValid
        if !artifact.changing && !artifact.extra.contains("check") =>
      CachePolicy.LocalOnly
    case other =>
      other
  }

  private def downloadUrl(url: String, keepHeaderChecksums: Boolean): F[DownloadResult] = {

    logger.checkingArtifact(url, artifact)

    val file = localFile(url, artifact.authentication.flatMap(_.userOpt))

    def run =
      if (url.startsWith("file:/") && !localArtifactsShouldBeCached)
        // for debug purposes, flaky with URL-encoded chars anyway
        // def filtered(s: String) =
        //   s.stripPrefix("file:/").stripPrefix("//").stripSuffix("/")
        // assert(
        //   filtered(url) == filtered(file.toURI.toString),
        //   s"URL: ${filtered(url)}, file: ${filtered(file.toURI.toString)}"
        // )
        checkFileExists(file, url)
      else {
        def maybeUpdate = for {
          needsUpdate <- shouldDownload(file, url, checkRemote = true)
          _ <- {
            val f: F[Either[ArtifactError, Unit]] =
              if (needsUpdate)
                remoteKeepErrors(
                  file,
                  url,
                  keepHeaderChecksums,
                  () => shouldDownloadSecondCheckBlocking(file)
                )
              else
                S.point(Right(()))
            EitherT(f)
          }
        } yield ()

        actualCachePolicy match {
          case CachePolicy.LocalOnly =>
            checkFileExists(file, url)
          case CachePolicy.LocalUpdateChanging | CachePolicy.LocalUpdate =>
            val e = for {
              _ <- EitherT(checkFileExists(file, url, log = false))
              _ <- maybeUpdate
            } yield ()
            e.run
          case CachePolicy.LocalOnlyIfValid =>
            val e = for {
              _           <- EitherT(checkFileExists(file, url, log = false))
              needsUpdate <- shouldDownload(file, url, checkRemote = false)
              _ <- {
                val e: Either[ArtifactError, Unit] =
                  if (needsUpdate) Left(new ArtifactError.FileTooOldOrNotFound(file.toString))
                  else Right(())
                EitherT(S.point(e))
              }
            } yield ()
            e.run
          case CachePolicy.UpdateChanging | CachePolicy.Update =>
            maybeUpdate.run
          case CachePolicy.FetchMissing =>
            checkSideArtifact
              .flatMap { _ =>
                EitherT(checkFileExists(file, url))
                  .leftFlatMap {
                    case nf: ArtifactError.NotFound =>
                      EitherT(
                        remoteKeepErrors(
                          file,
                          url,
                          keepHeaderChecksums,
                          () => !checkFileExistsBlocking(file, url)
                        )
                      )
                    case other =>
                      EitherT.fromEither(Left(other))
                  }
              }
              .run
          case CachePolicy.ForceDownload =>
            remoteKeepErrors(file, url, keepHeaderChecksums, () => true)
        }
      }

    val run0 =
      if (artifact.changing && !cachePolicy.acceptsChangingArtifacts)
        S.point[Either[ArtifactError, Unit]](Left(new ArtifactError.ForbiddenChangingArtifact(url)))
      else
        run

    run0.map(e => DownloadResult(url, file, e.left.toOption))
  }

  def download: F[Seq[DownloadResult]] = {

    val mainTask = downloadUrl(artifact.url, keepHeaderChecksums = true)

    def checksumRes(c: String): Seq[F[DownloadResult]] =
      artifact.checksumUrls.get(c).toSeq.map { url =>
        downloadUrl(url, keepHeaderChecksums = false)
      }

    mainTask.flatMap { r =>
      val l0 =
        if (r.errorOpt.isEmpty) {
          val l = actualChecksums.map { c =>
            val candidate = FileCache.auxiliaryFile(r.file, c)
            blockingIO(candidate.exists()).map {
              case false => checksumRes(c)
              case true =>
                def fallbackUrl = s"${artifact.url}.${c.toLowerCase(Locale.ROOT).filter(_ != '-')}"
                val url         = artifact.checksumUrls.getOrElse(c, fallbackUrl)
                Seq(S.point(DownloadResult(url, candidate)))
            }
          }
          S.gather(l).flatMap(l => S.gather(l.flatten))
        }
        else {
          val l = actualChecksums.flatMap(checksumRes)
          S.gather(l)
        }
      l0.map(r +: _)
    }
  }

}

object Downloader {

  /** The content length of a download we are watching another thread (or process) run
    *
    * Looking it up costs a HEAD request, and watching re-checks the download every 20 ms, so the
    * answer is remembered for as long as we keep watching that download.
    */
  private final class WatchedLength {
    private var lenOpt    = Option.empty[Option[Long]]
    def isEmpty: Boolean  = lenOpt.isEmpty
    def get: Option[Long] = lenOpt.flatten
    def getOrElseUpdate(compute: => Option[Long]): Option[Long] = {
      if (lenOpt.isEmpty)
        lenOpt = Some(compute)
      lenOpt.flatten
    }
  }

  private[cache] lazy val throwExceptions =
    java.lang.Boolean.getBoolean("coursier.cache.throw-exceptions")

  private val checksumHeader          = Seq("MD5", "SHA1", "SHA256")
  private val httpResponseCodeMessage = ".*HTTP response code: ([0-9]+).*".r

  private[internal] def tooManyRequestsResponseCode = 429
  private def requestTimeoutResponseCode            = 408

  private def retryableHttpResponseCode(e: IOException): Option[Int] =
    Option(e.getMessage)
      .collect {
        case httpResponseCodeMessage(responseCode) => responseCode.toInt
      }
      .filter(CacheUrl.retryableResponseCodes)

  private def retryAfter(conn: URLConnection, clock: Clock): Option[FiniteDuration] =
    conn match {
      case conn0: HttpURLConnection =>
        Option(conn0.getHeaderField("Retry-After"))
          .flatMap(parseRetryAfter(_, clock))
      case _ =>
        None
    }

  private def parseRetryAfter(value: String, clock: Clock): Option[FiniteDuration] = {
    val trimmed = value.trim
    val fromSeconds =
      Try(FiniteDuration(trimmed.toLong, SECONDS)).toOption
        .filter(_ >= Duration.Zero)

    def fromHttpDate =
      Try(DateTimeFormatter.RFC_1123_DATE_TIME.parse(trimmed))
        .map { temporal =>
          JDuration.between(clock.instant(), Instant.from(temporal)).toMillis
        }
        .toOption
        .filter(_ >= 0L)
        .map(millis => FiniteDuration(millis, MILLISECONDS))

    fromSeconds.orElse(fromHttpDate)
  }

  /** Whether the body of a response is gzip-encoded, which we decode while downloading it
    *
    * We never send `Accept-Encoding`, but some servers send gzip anyway, like S3 for objects stored
    * with that encoding.
    */
  private def isGzipEncoded(conn: URLConnection): Boolean =
    conn.getContentEncoding == "gzip"

  /** Whether the body of a response is chunked, in which case its `Content-Length`, if any, is to
    * be ignored
    */
  private def isChunked(conn: URLConnection): Boolean =
    Option(conn.getHeaderField("Transfer-Encoding"))
      .exists(_.split(',').exists(_.trim.equalsIgnoreCase("chunked")))

  /** Thrown when a connection is closed before we got the whole response */
  private final class IncompleteResponseException(received: Long, expected: Long)
      extends IOException(s"Incomplete response: got $received B, expected $expected B")

  /** The `Last-Modified` time of a response, in milliseconds since the epoch
    *
    * `URLConnection#getLastModified` parses the header with the deprecated `Date.parse`, which
    * rejects some of the names of UTC servers send - JitPack used to send
    * `Wed, 09 Jan 2019 18:50:09 Z` - and returns 0 for those. Downloaded files then get the time
    * they were written at rather than the remote one, and update checks, having no remote time to
    * compare to, download the file again every time.
    */
  private def lastModified(conn: URLConnection): Option[Long] =
    Some(conn.getLastModified)
      .filter(_ > 0L)
      .orElse(Option(conn.getHeaderField("Last-Modified")).flatMap(parseHttpDate))

  private val utcZoneSuffix = "(.*)\\s+(?i:Z|UTC|UT)".r

  private[cache] def parseHttpDate(value: String): Option[Long] = {
    val trimmed = value.trim
    val normalized = trimmed match {
      case utcZoneSuffix(dateTime) => s"$dateTime GMT"
      case _                       => trimmed
    }
    Try(Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(normalized)).toEpochMilli)
      .toOption
      .filter(_ > 0L)
  }

  /** Copies `in` to `out`
    *
    * @return
    *   how much of the file was downloaded in total, `alreadyDownloaded` included
    */
  private def readFullyTo(
    in: InputStream,
    out: OutputStream,
    logger: CacheLogger,
    url: String,
    alreadyDownloaded: Long,
    bufferSize: Int
  ): Long = {

    // not Array.fill, which sets the elements one by one, for each and every download
    val b = new Array[Byte](bufferSize)

    @tailrec
    def helper(count: Long): Long = {
      val read = in.read(b)
      if (read >= 0) {
        out.write(b, 0, read)
        out.flush()
        logger.downloadProgress(url, count + read)
        helper(count + read)
      }
      else
        count
    }

    helper(alreadyDownloaded)
  }

  /** What a rate-limited host means for the retry loop
    *
    * Note this is a `Throttled` rather than a `Failed`: nothing failed, and spending the attempts
    * kept for real failures on a server that is working - and that told us exactly when to come
    * back - is how a resolution ends up giving up a third of a second in.
    */
  private def throttleOutcome(hostThrottle: HostThrottle, url: String): Retry.Outcome =
    hostThrottle.holdOff(url) match {
      case HostThrottle.Clear      => Retry.Throttled(None)
      case HostThrottle.Wait(d)    => Retry.Throttled(Some(d))
      case HostThrottle.TooLong(_) => Retry.GiveUp
    }

  /** Whether `e` says that no connection to the host could be established
    *
    * A read timeout is not one: the host answered, it is only slow. The JDK reports both timeouts
    * with the same exception, so its message is all that tells them apart.
    */
  private def isConnectFailure(e: Throwable): Boolean =
    e match {
      case _: java.net.ConnectException       => true
      case _: java.net.NoRouteToHostException => true
      case _: java.net.UnknownHostException   => true
      case e: java.net.SocketTimeoutException =>
        Option(e.getMessage).exists(_.equalsIgnoreCase("connect timed out"))
      case _ => false
    }

  /** Records `e` against `url`'s host if it is a connection failure
    *
    * Called once the retry loop of a download is over, rather than for each of its attempts: a few
    * failed attempts in a row are what the retries are there for, and counting each of them had a
    * DNS lookup failing for a few milliseconds leave the whole host unreachable for a minute.
    *
    * A connection that failed after a redirect isn't recorded: it is about another host than
    * `url`'s, which did answer us.
    */
  private def recordConnectFailure(
    hostThrottle: HostThrottle,
    url: String,
    mark: Long,
    e: Throwable
  ): Unit =
    if (isConnectFailure(e) && !CacheUrl.failedAfterRedirect(e))
      hostThrottle.connectionFailed(url, mark)

  /** Stands for "this host could not be reached lately, so no request was sent"
    *
    * Its cause is an `IOException`, like the one of the connection failures it stands in for, so
    * that the cache handles both alike: a not-found error cached for the artifact, in particular,
    * is kept and returned, rather than forgotten (see `remoteKeepErrors`).
    */
  private def unreachable(url: String, left: FiniteDuration): ArtifactError.DownloadError = {
    val message =
      s"Not downloading $url: connections to its host kept failing, not trying it again for " +
        s"${(left.toMillis + 999L) / 1000L} s"
    new ArtifactError.DownloadError(message, Some(new UnreachableHostException(message)))
  }

  /** What [[unreachable]] errors are caused by, standing for the connection that wasn't made */
  private final class UnreachableHostException(message: String) extends IOException(message)

  /** Records a host's pause, and reports it if this 429 is what started it
    *
    * The downloads that then wait it out don't report anything of their own: what is worth saying
    * is that the host asked us to slow down, not that each of six threads found out about it.
    */
  private def rateLimited(
    hostThrottle: HostThrottle,
    logger: CacheLogger,
    url: String,
    retryAfterOpt: Option[FiniteDuration]
  ): Unit =
    for (delay <- hostThrottle.rateLimited(url, retryAfterOpt))
      logger.rateLimited(url, delay)

  /** Stands for "this host is still holding us off, so no request was sent"
    *
    * Reusing `RetryableHttpError` rather than inventing an error of its own is deliberate: the
    * hold-off is only ever there because this host answered a sibling download with a 429, which is
    * what this request would have got as well - and `left` is how much of that pause is still to
    * run, so that an artifact which runs out of budget waiting still reports what it waited on.
    */
  private def heldOff(
    url: String,
    left: FiniteDuration,
    userAgent: String
  ): ArtifactError.RetryableHttpError =
    new ArtifactError.RetryableHttpError(
      url,
      tooManyRequestsResponseCode,
      Some(left),
      Some(userAgent)
    )

  private lazy val maxRetryAfterOpt: Option[FiniteDuration] =
    CacheEnv.defaultMaxHttpRetryAfter(CacheEnv.maxHttpRetryAfter.read())
  private def retryAfterValue(value: FiniteDuration): FiniteDuration =
    maxRetryAfterOpt match {
      case None                => value
      case Some(maxRetryAfter) => maxRetryAfter.min(value)
    }

  private def downloading[T](
    url: String,
    file: File,
    retry: Retry,
    hostThrottle: HostThrottle,
    logger: CacheLogger
  )(
    f: => Either[ArtifactError, T],
    ifLocked: => Option[Either[ArtifactError, T]]
  ): Either[ArtifactError, T] = {
    val connectionMark = hostThrottle.connectionMark(url)
    try
      retry.retryOpt0 {
        val res0 = CacheLocks.withDownloadLock(file) {
          try f
          catch {
            case nfe: FileNotFoundException if nfe.getMessage != null =>
              Left(new ArtifactError.NotFound(nfe.getMessage))
          }
        }

        res0.orElse(ifLocked) match {
          case Some(Left(e: ArtifactError.InternalServerError))
              if CacheUrl.retryableResponseCodes(e.responseCode) =>
            // throw the exception, so that Retry catches it and can make other attempts
            throw e
          case Some(Left(e: ArtifactError.RequestTimeout)) =>
            // throw the exception, so that Retry catches it and can make other attempts
            throw e
          case Some(Left(e: ArtifactError.RetryableHttpError)) =>
            // throw the exception, so that Retry catches it and can make other attempts
            throw e
          case other => other
        }
      } {
        case e: ArtifactError.InternalServerError =>
          Retry.HttpFailed(e.retryAfterOpt.map(retryAfterValue))
        case e: ArtifactError.RequestTimeout =>
          Retry.HttpFailed(e.retryAfterOpt.map(retryAfterValue))
        case _: ArtifactError.RetryableHttpError =>
          throttleOutcome(hostThrottle, url)
        case _: AccessDeniedException if Properties.isWin => Retry.Failed(None)
        case _: SSLException                              => Retry.Failed(None)
        // a DNS lookup failure, which is transient often enough to be worth another attempt
        case _: java.net.UnknownHostException => Retry.Failed(None)
        case _: java.net.SocketException      => Retry.Failed(None)
        // a connect or read timeout: the connection went quiet rather than failed, and the next
        // attempt resumes from what the .part file already holds. Note this is an
        // InterruptedIOException, not a SocketException, so the case above doesn't cover it.
        case _: java.net.SocketTimeoutException => Retry.Failed(None)
        // the connection was closed midway: the next attempt resumes from the .part file too
        case _: IncompleteResponseException => Retry.Failed(None)
        // Is that case really necessary?
        case e: IOException
            if Downloader.retryableHttpResponseCode(e).nonEmpty =>
          if (retryableHttpResponseCode(e).contains(tooManyRequestsResponseCode)) {
            // no connection left to read a Retry-After from, so the throttle picks the pause
            rateLimited(hostThrottle, logger, url, None)
            throttleOutcome(hostThrottle, url)
          }
          else
            Retry.HttpFailed(None)
      }
    catch {
      case UnknownProtocol(e, msg0) =>
        val docUrl = "https://get-coursier.io/docs/extra.html#extra-protocols"

        val msg = List(
          s"Caught ${e.getClass.getName} ($msg0) while downloading $url.",
          s"Visit $docUrl to learn how to handle custom protocols."
        ).mkString(" ")

        val ex = new ArtifactError.DownloadError(msg, Some(e))

        Left(ex)
      // TODO Allow to log those exceptions.
      case ex: ArtifactError =>
        if (throwExceptions)
          throw ex
        else
          Left(ex)
      case NonFatal(e) =>
        recordConnectFailure(hostThrottle, url, connectionMark, e)
        val ex = new ArtifactError.DownloadError(
          s"Caught ${e.getClass().getName()}${Option(e.getMessage).fold("")(" (" + _ + ")")} while downloading $url",
          Some(e)
        )
        if (throwExceptions)
          throw ex
        else
          Left(ex)
    }
  }

  private object UnknownProtocol {
    def unapply(t: Throwable): Option[(MalformedURLException, String)] = t match {
      case ex: MalformedURLException if ex.getMessage.startsWith("unknown protocol: ") =>
        Some((ex, ex.getMessage))
      case _ => None
    }
  }

  private def contentLength(
    url: String,
    authentication: Option[Authentication],
    followHttpToHttpsRedirections: Boolean,
    followHttpsToHttpRedirections: Boolean,
    credentials: Seq[DirectCredentials],
    sslSocketFactoryOpt: Option[SSLSocketFactory],
    hostnameVerifierOpt: Option[HostnameVerifier],
    authRealmOpt: Option[String],
    logger: CacheLogger,
    maxRedirectionsOpt: Option[Int],
    connectTimeout: Option[FiniteDuration],
    readTimeout: Option[FiniteDuration],
    userAgentOpt: Option[String]
  ): Either[ArtifactError, Option[Long]] = {

    var conn: URLConnection = null

    try {
      conn = ConnectionBuilder(url)
        .copy(
          authentication = authentication,
          followHttpToHttpsRedirections = followHttpToHttpsRedirections,
          followHttpsToHttpRedirections = followHttpsToHttpRedirections,
          autoCredentials = credentials,
          sslSocketFactoryOpt = sslSocketFactoryOpt,
          hostnameVerifierOpt = hostnameVerifierOpt,
          authRealmOpt = authRealmOpt,
          method = "HEAD",
          maxRedirectionsOpt = maxRedirectionsOpt,
          connectTimeout = connectTimeout,
          readTimeout = readTimeout,
          userAgentOpt = userAgentOpt
        )
        .connection()

      conn match {
        case c: HttpURLConnection =>
          logger.gettingLength(url)

          var success = false
          try {
            val len = Some(c.getContentLengthLong)
              .filter(_ >= 0L)
              // the encoded length, while the cache holds the decoded content
              .filter(_ => !isGzipEncoded(c))

            success = true
            logger.gettingLengthResult(url, len)

            Right(len)
          }
          finally if (!success)
              logger.gettingLengthResult(url, None)

        case other =>
          Left(
            new ArtifactError.DownloadError(
              s"Cannot do HEAD request with connection $other ($url)",
              None
            )
          )
      }
    }
    finally if (conn != null)
        CacheUrl.closeConn(conn)
  }

}
