package coursier.cache

import java.io.{Serializable => _, _}
import java.math.BigInteger
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{
  AccessDeniedException,
  FileAlreadyExistsException,
  Files,
  NoSuchFileException,
  Path,
  StandardCopyOption
}
import java.security.MessageDigest
import java.time.Clock
import java.util.Locale
import java.util.concurrent.ExecutorService
import javax.net.ssl.{HostnameVerifier, SSLSocketFactory}

import coursier.cache.internal.{
  ArchiveIntegrity,
  Downloader,
  DownloadResult,
  FileCacheHelpers,
  FileUtil,
  Retry
}
import coursier.credentials.{Credentials, DirectCredentials, FileCredentials}
import coursier.paths.CachePath
import coursier.util.{Artifact, EitherT, Sync, Task, WebPage}
import coursier.util.Monad.ops._
import dataclass.{data, since}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.{Duration, FiniteDuration}
import scala.util.Properties
import scala.util.control.NonFatal

// format: off
@data(deprecatedSetters = true, deprecatedSettersMessage = "Use copy instead", deprecatedSettersSince = "2.1.25") case class FileCache[F[_]](
  location: File,
  cachePolicies: Seq[CachePolicy] = CacheDefaults.cachePolicies,
  checksums: Seq[Option[String]] = CacheDefaults.checksums,
  credentials: Seq[Credentials] = CacheDefaults.credentials,
  logger: CacheLogger = CacheLogger.nop,
  pool: ExecutorService = CacheDefaults.pool,
  ttl: Option[Duration] = CacheDefaults.ttl,
  localArtifactsShouldBeCached: Boolean = false,
  followHttpToHttpsRedirections: Boolean = true,
  followHttpsToHttpRedirections: Boolean = false,
  maxRedirections: Option[Int] = CacheDefaults.maxRedirections,
  @deprecated("Unused, use retry instead", "2.1.11")
    sslRetry: Int = CacheDefaults.retryCount,
  sslSocketFactoryOpt: Option[SSLSocketFactory] = None,
  hostnameVerifierOpt: Option[HostnameVerifier] = None,
  retry: Int = CacheDefaults.retryCount,
  bufferSize: Int = CacheDefaults.bufferSize,
  @since
    classLoaders: Seq[ClassLoader] = Nil,
  @since
    clock: Clock = Clock.systemDefaultZone(),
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
    userAgent: Option[String] = None,
    hostThrottle: HostThrottle = CacheDefaults.hostThrottle,
    maxThrottleWait: Option[FiniteDuration] = CacheDefaults.maxThrottleWait,
  @since
    // the realm the server is assumed to ask for, see withAuthRealm
    authRealmOpt: Option[String] = None,
    // whether to fail on HTTP 203 responses rather than cache their body, see ArtifactError.NonAuthoritative
    rejectNonAuthoritativeResponses: Boolean = false,
  @since
    // backoff after a server answered with an error worth retrying (a 503, a 408, …)
    httpRetryBackoffInitialDelay: FiniteDuration = CacheDefaults.httpRetryBackoffInitialDelay,
    httpRetryBackoffMaxDelay: Option[FiniteDuration] = CacheDefaults.httpRetryBackoffMaxDelay,
  @since
    // whether to go through the cache server the environment points at, see remoteCacheSubstitute
    allowCacheSubstitution: Boolean = true
)(implicit
  val sync: Sync[F]
) extends Cache[F] with Cache.HasLocation with Cache.HasExecutionContext with Cache.WithLogger[F, FileCache[F]] with Cache.Default[F] with FileCacheHelpers[F] {
  // format: on

  private def S = sync

  private lazy val canonicalLocationPrefix: String =
    location.getCanonicalPath.stripSuffix(File.separator) + File.separator

  /** Binary compatibility stub, not meant to be called from source
    *
    * The default of `copy`'s implicit parameter list, as coursier 2.1.25 compiled it: code built
    * against that version calls it, then the `copy` overload with the same fields, when it calls
    * `copy` without an implicit `Sync` in scope. Its index moves with every field added, and the
    * compiler only generates the current one, so the former ones have to be kept by hand, with the
    * fields of their time.
    */
  // format: off
  private[cache] def copy$default$30(
    location: File,
    cachePolicies: Seq[CachePolicy],
    checksums: Seq[Option[String]],
    credentials: Seq[Credentials],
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
    retry: Int,
    bufferSize: Int,
    classLoaders: Seq[ClassLoader],
    clock: Clock,
    retryBackoffInitialDelay: FiniteDuration,
    retryBackoffMultiplier: Double,
    retryBackoffMaxDelay: Option[FiniteDuration],
    retryPollMaxDelay: Option[FiniteDuration],
    connectTimeout: Option[FiniteDuration],
    readTimeout: Option[FiniteDuration],
    userAgent: Option[String],
    hostThrottle: HostThrottle,
    maxThrottleWait: Option[FiniteDuration],
    authRealmOpt: Option[String],
    rejectNonAuthoritativeResponses: Boolean
  ): Sync[F] = sync
  // format: on

  private val retry0 =
    Retry(
      retry,
      retryBackoffInitialDelay,
      retryBackoffMultiplier,
      retryBackoffMaxDelay,
      retryPollMaxDelay,
      maxThrottleWait,
      httpRetryBackoffInitialDelay,
      httpRetryBackoffMaxDelay
    )

  private def readAllBytes(path: Path): Array[Byte] =
    retry0.retry {
      Files.readAllBytes(path)
    } {
      case _: AccessDeniedException if Properties.isWin =>
    }

  private lazy val allCredentials0 =
    credentials.flatMap(_.get())

  def allCredentials: F[Seq[DirectCredentials]] =
    S.delay(allCredentials0)

  def withLocation(location: String): FileCache[F] =
    copy(location = new File(location))
  def noCredentials: FileCache[F] =
    copy(credentials = Nil)
  def addCredentials(credentials: Credentials*): FileCache[F] =
    copy(credentials = this.credentials ++ credentials)
  def addFileCredentials(credentialFile: File): FileCache[F] =
    copy(credentials = this.credentials :+ FileCredentials(credentialFile.getAbsolutePath))
  def withTtl(ttl: Duration): FileCache[F] =
    copy(ttl = Some(ttl))
  def withSslSocketFactory(sslSocketFactory: SSLSocketFactory): FileCache[F] =
    copy(sslSocketFactoryOpt = Some(sslSocketFactory))
  def withHostnameVerifier(hostnameVerifier: HostnameVerifier): FileCache[F] =
    copy(hostnameVerifierOpt = Some(hostnameVerifier))

  /** Assumes the servers we talk to ask for `realm`, before any of them has said so.
    *
    * Credentials that name a realm are held back until the server sends a challenge naming that
    * same realm, which costs an anonymous round trip per artifact, and only works for servers that
    * do challenge us. Ones that answer an unauthenticated request with something other than a 401 -
    * Azure DevOps artifact feeds answer 203, with a sign-in page as the body - never get their
    * credentials at all.
    *
    * Setting the realm up-front sends those credentials on the first request. It applies to every
    * host this cache talks to, so it is only sensible when the realm is unambiguous.
    *
    * This covers the credentials an artifact or a repository carries, which are sent as soon as
    * they apply. The ones picked up from credential files or the environment are optional, and stay
    * held back until a server challenges us whatever realm is assumed here.
    */
  def withAuthRealm(realm: String): FileCache[F] =
    copy(authRealmOpt = Some(realm))
  def withMaxRedirections(max: Int): FileCache[F] =
    copy(maxRedirections = Some(max))

  /** Sets the `User-Agent` sent when fetching metadata or artifacts.
    *
    * Repositories ask tools to identify themselves with a name, a version, and a contact, in the
    * RFC 9110 form `product (comment)`:
    * {{{
    * Coursier/2.1 (contact: ops@example.com)
    * Coursier/2.1 (mailto:ops@example.com)
    * Coursier/2.1 (Example Corp; +https://example.com/build-policy)
    * }}}
    * Maven Central singles out the generic defaults HTTP clients send - `Java/17` and the like - as
    * the thing to avoid, see https://central.sonatype.org/faq/429-tooling-provider/
    *
    * Left unset, coursier sends `Coursier/2.1 (+https://github.com/coursier)`, adding a `ci`
    * comment token when the `CI` environment variable is set, which the `coursier.http.agent` Java
    * property overrides.
    */
  def withUserAgent(userAgent: String): FileCache[F] =
    copy(userAgent = Some(userAgent))

  def localFile(url: String, user: Option[String] = None): File =
    FileCache.localFile0(url, location, user, localArtifactsShouldBeCached)

  /** Records the directories of `files` as used now, like fetching them does
    *
    * Meant for tools that keep the result of a resolution, and reuse it without going through
    * coursier: calling this when reusing it keeps `cs cache prune` from removing its files.
    *
    * @return
    *   false if some of `files` don't exist anymore, in which case the result shouldn't be reused,
    *   and should be computed again instead
    */
  def markUsed(files: Seq[Path]): Boolean =
    CacheUsage.markUsed(location.toPath, files, clock.instant())

  import FileCache.{auxiliaryFile, clearAuxiliaryFiles}

  override def loggerOpt: Some[CacheLogger] =
    Some(logger)

  private val checksums0      = if (checksums.isEmpty) Seq(None) else checksums
  private val actualChecksums = checksums0.flatMap(_.toSeq).distinct

  private def download(
    artifact: Artifact,
    cachePolicy: CachePolicy,
    ttl: Option[Duration]
  ): F[Seq[DownloadResult]] =
    Downloader(
      artifact,
      cachePolicy,
      location,
      actualChecksums,
      allCredentials,
      logger,
      pool,
      ttl,
      localArtifactsShouldBeCached,
      followHttpToHttpsRedirections,
      followHttpsToHttpRedirections,
      maxRedirections,
      retry,
      sslSocketFactoryOpt,
      hostnameVerifierOpt,
      bufferSize,
      classLoaders,
      clock,
      retryCount = retry,
      retryBackoffInitialDelay = retryBackoffInitialDelay,
      retryBackoffMultiplier = retryBackoffMultiplier,
      retryBackoffMaxDelay = retryBackoffMaxDelay,
      retryPollMaxDelay = retryPollMaxDelay,
      connectTimeout = connectTimeout,
      readTimeout = readTimeout,
      userAgentOpt = userAgent,
      hostThrottle = hostThrottle,
      maxThrottleWait = maxThrottleWait,
      authRealmOpt = authRealmOpt,
      rejectNonAuthoritativeResponses = rejectNonAuthoritativeResponses,
      httpRetryBackoffInitialDelay = httpRetryBackoffInitialDelay,
      httpRetryBackoffMaxDelay = httpRetryBackoffMaxDelay
    ).download

  // Should have been private[coursier]
  def validateChecksum(
    artifact: Artifact,
    sumType: String
  ): EitherT[F, ArtifactError, Unit] = {

    val localFile0 = localFile(artifact.url, artifact.authentication.flatMap(_.userOpt))

    val headerSumFile = Seq(auxiliaryFile(localFile0, sumType))
    val downloadedSumFile = artifact.checksumUrls.get(sumType).map { sumUrl =>
      localFile(sumUrl, artifact.authentication.flatMap(_.userOpt))
    }

    def check(recomputeDigest: Boolean): Either[ArtifactError, Unit] =
      (headerSumFile ++ downloadedSumFile.toSeq).find(_.exists()) match {
        case Some(sumFile) =>
          val sumOpt = CacheChecksum.parseRawChecksum(readAllBytes(sumFile.toPath))

          sumOpt match {
            case None =>
              Left(new ArtifactError.ChecksumFormatError(sumType, sumFile.getPath))

            case Some(sum) =>
              val calculatedSum: BigInteger =
                FileCache.persistedDigest(
                  canonicalLocationPrefix,
                  sumType,
                  localFile0,
                  retry0,
                  recompute = recomputeDigest
                )

              if (sum == calculatedSum)
                Right(())
              else
                Left(new ArtifactError.WrongChecksum(
                  sumType,
                  calculatedSum.toString(16),
                  sum.toString(16),
                  localFile0.getPath,
                  sumFile.getPath
                ))
          }

        case None =>
          val err = new ArtifactError.ChecksumNotFound(sumType, localFile0.getPath)
          Left(err): Either[ArtifactError, Unit]
      }

    EitherT {
      S.schedule(pool) {
        try
          check(recomputeDigest = false) match {
            case Left(_: ArtifactError.WrongChecksum) =>
              // The persisted digest of the file can be stale, if another thread or process
              // replaced the file (an update of a changing artifact) while it was being computed,
              // and the checksum file may have been updated in the meantime. Check again from
              // scratch before deeming the file corrupt, which gets it deleted.
              check(recomputeDigest = true)
            case other => other
          }
        catch {
          case _: NoSuchFileException =>
            // another thread or process removed the file or its checksum file in the meantime
            Left(new ArtifactError.ConcurrentlyModified(localFile0.getPath))
        }
      }
    }
  }

  private[coursier] def finalLocalPath(artifact: Artifact): F[File] = {

    val artifactTask = allCredentials.map { allCredentials =>
      if (artifact.authentication.isEmpty) {
        val authOpt = allCredentials
          .find(_.autoMatches(artifact.url, None))
          .map(_.authentication)
        artifact.copy(authentication = authOpt)
      }
      else
        artifact
    }

    artifactTask.map { artifact0 =>
      FileCache.localFile0(
        artifact0.url,
        location,
        artifact0.authentication.flatMap(_.userOpt),
        localArtifactsShouldBeCached
      )
    }
  }

  def filePerPolicy(
    artifact: Artifact,
    policy: CachePolicy,
    retry: Int = retry
  ): EitherT[F, ArtifactError, File] =
    filePerPolicy(artifact, policy, retry, ttl)

  /** Like the public `filePerPolicy`, but with a TTL other than this cache's */
  private[coursier] def filePerPolicy(
    artifact: Artifact,
    policy: CachePolicy,
    retry: Int,
    ttl: Option[Duration]
  ): EitherT[F, ArtifactError, File] = {

    val artifact0 = allCredentials.map { allCredentials =>
      if (artifact.authentication.isEmpty) {
        val authOpt = allCredentials
          .find(_.autoMatches(artifact.url, None))
          .map(_.authentication)
        artifact.copy(authentication = authOpt)
      }
      else
        artifact
    }

    EitherT[F, ArtifactError, Artifact](artifact0.map(Right(_)))
      .flatMap { a =>
        filePerPolicy0(a, policy, retry, ttl)
      }
      .flatMap { f =>
        EitherT[F, ArtifactError, File] {
          S.delay {
            CacheUsage.markUsed(location.toPath, f.toPath, clock.instant())
            Right(f)
          }
        }
      }
  }

  private def filePerPolicy0(
    artifact: Artifact,
    policy: CachePolicy,
    retry: Int,
    ttl: Option[Duration]
  ): EitherT[F, ArtifactError, File] =
    EitherT {
      download(
        artifact,
        cachePolicy = policy,
        ttl = ttl
      ).map { results =>
        val resultsMap = results
          .map {
            case res => res.url -> res.errorOpt
          }
          .toMap

        val checksumResults = checksums0.map {
          case None => None
          case Some(c) =>
            val url = artifact.checksumUrls.getOrElse(
              c,
              s"${artifact.url}.${c.toLowerCase(Locale.ROOT).filter(_ != '-')}"
            )
            Some((c, url, resultsMap.get(url)))
        }
        val checksum = checksumResults.collectFirst {
          case None => None
          case Some((c, _, Some(errorOpt))) if errorOpt.isEmpty =>
            Some(c)
        }
        def checksumErrors: Seq[(String, String)] = checksumResults.collect {
          case Some((c, url, None)) =>
            // shouldn't happen, the download method must have returned results for this…
            c -> s"$url not downloaded"
          case Some((c, _, Some(Some(e)))) =>
            c -> e.describe
        }

        val res = results.head
        res.errorOpt.toLeft(()).flatMap { _ =>
          checksum match {
            case None =>
              // FIXME All the checksums should be in the error, possibly with their URLs
              //       from artifact0.checksumUrls
              Left(new ArtifactError.ChecksumErrors(checksumErrors))
            case Some(c) => Right((res.file, c))
          }
        }
      }
    }.flatMap {
      case (f, None) => EitherT(S.point[Either[ArtifactError, File]](Right(f)))
      case (f, Some(c)) =>
        validateChecksum(artifact, c).map(_ => f)
    }.leftFlatMap {
      case err: ArtifactError.WrongChecksum =>
        val badFile         = localFile(artifact.url, artifact.authentication.flatMap(_.userOpt))
        val badChecksumFile = new File(err.sumFile)
        val foundBadFileInCache = {
          val location0 = canonicalLocationPrefix
          badFile.getCanonicalPath.startsWith(location0) &&
          badChecksumFile.getCanonicalPath.startsWith(location0)
        }
        if (retry <= 0 || !foundBadFileInCache)
          EitherT(S.point(Left(err)))
        else
          EitherT {
            S.schedule[Either[ArtifactError, Unit]](pool) {
              assert(foundBadFileInCache)
              // clear the persisted digest first, so that threads validating the file in the
              // meantime don't find a digest for a file that's not there anymore
              clearAuxiliaryFiles(badFile)
              badFile.delete()
              badChecksumFile.delete()
              logger.removedCorruptFile(artifact.url, Some(err.describe))
              Right(())
            }
          }.flatMap { _ =>
            filePerPolicy0(artifact, policy, retry - 1, ttl)
          }
      case err: ArtifactError.ChecksumNotFound =>
        if (retry <= 0)
          EitherT(S.point(Left(err)))
        else
          filePerPolicy0(artifact, policy, retry - 1, ttl)
      case err: ArtifactError.ConcurrentlyModified =>
        if (retry <= 0)
          EitherT(S.point(Left(err)))
        else
          filePerPolicy0(artifact, policy, retry - 1, ttl)
      case err =>
        EitherT(S.point(Left(err)))
    }

  def file(artifact: Artifact): EitherT[F, ArtifactError, File] =
    file(artifact, retry)

  def file(artifact: Artifact, retry: Int): EitherT[F, ArtifactError, File] =
    remoteCacheSubstitute match {
      case Some(remoteCache) =>
        ensureLoggerIsInitialized[ArtifactError].flatMap(_ => remoteCache.file(artifact))
      case None =>
        fileWith(artifact, retry, cachePolicies, ttl)
    }

  /** Like [[file]], also checking the integrity of archives
    *
    * An integrity file is written next to valid archives, so that they're not checked again. If
    * this cache defers to a cache server, the server is the one checking archives.
    */
  override def fileWithIntegrityCheck(
    artifact: Artifact
  )(implicit S: Sync[F]): EitherT[F, ArtifactError, File] =
    fileWithIntegrityCheck0(artifact)

  private def fileWithIntegrityCheck0(artifact: Artifact): EitherT[F, ArtifactError, File] =
    fileWithChecks0(artifact, integrityCheck = true, expectedChecksum = None)

  /** Like [[file]], optionally checking the integrity of archives, and checking that the file has
    * the expected checksum
    *
    * The checksum of the file is persisted alongside it, like [[validateChecksum]] does, so that
    * it's not computed again. If it's not the expected one, the file is deleted and downloaded
    * again once. If this cache defers to a cache server, the server is the one doing that.
    */
  override def fileWithChecks(
    artifact: Artifact,
    integrityCheck: Boolean,
    expectedChecksum: Option[ExpectedChecksum]
  )(implicit S: Sync[F]): EitherT[F, ArtifactError, File] =
    fileWithChecks0(artifact, integrityCheck, expectedChecksum)

  private def fileWithChecks0(
    artifact: Artifact,
    integrityCheck: Boolean,
    expectedChecksum: Option[ExpectedChecksum]
  ): EitherT[F, ArtifactError, File] =
    remoteCacheSubstitute match {
      case Some(remoteCache) =>
        ensureLoggerIsInitialized[ArtifactError].flatMap { _ =>
          remoteCache.fileWithChecks(artifact, integrityCheck, expectedChecksum)(remoteCache.sync)
        }
      case None =>
        fileWith(
          artifact,
          retry,
          cachePolicies,
          ttl,
          archiveIntegrityCheck = integrityCheck,
          expectedChecksum = expectedChecksum
        )
    }

  /** Gets `artifact` from this cache, with cache policies and a TTL other than this cache's
    *
    * Unlike [[file]], this never goes through a cache server.
    *
    * @param archiveIntegrityCheck
    *   whether to check the integrity of `artifact`, an archive, like [[fileWithIntegrityCheck]]
    *   does
    * @param expectedChecksum
    *   checksum `artifact` is expected to have, see [[fileWithChecks]]
    */
  private[coursier] def fileWith(
    artifact: Artifact,
    retry: Int,
    cachePolicies: Seq[CachePolicy],
    ttl: Option[Duration],
    archiveIntegrityCheck: Boolean = false,
    expectedChecksum: Option[ExpectedChecksum] = None
  ): EitherT[F, ArtifactError, File] = {
    def download: EitherT[F, ArtifactError, File] =
      ensureLoggerIsInitialized[ArtifactError].flatMap { _ =>
        cachePolicies.tail.map(filePerPolicy(artifact, _, retry, ttl))
          .foldLeft(filePerPolicy(artifact, cachePolicies.head, retry, ttl))(_ orElse _)
      }
    if (archiveIntegrityCheck || expectedChecksum.nonEmpty)
      EitherT(
        ArchiveIntegrity.checkedDownload(
          location,
          artifact.url,
          archiveIntegrityCheck,
          expectedChecksum,
          (f, sumType) => FileCache.persistedDigest(canonicalLocationPrefix, sumType, f, retry0),
          download.run
        )
      )
    else
      download
  }

  private[coursier] def fetchPerPolicy(
    artifact: Artifact,
    policy: CachePolicy
  ): EitherT[F, String, String] = {

    val (artifact0, links) =
      if (artifact.url.endsWith("/.links"))
        (artifact.copy(url = artifact.url.stripSuffix(".links")), true)
      else (artifact, false)

    filePerPolicy(artifact0, policy).leftMap(_.describe).flatMap { f =>

      def notFound(f: File) = Left(s"${f.getCanonicalPath} not found")

      def read(f: File) =
        try {
          val content =
            if (links) {
              val linkFile = auxiliaryFile(f, "links")
              if (f.getName == ".directory" && linkFile.isFile)
                new String(readAllBytes(linkFile.toPath), UTF_8)
              else
                WebPage.listElements(
                  artifact0.url,
                  new String(readAllBytes(f.toPath), UTF_8)
                ).mkString("\n")
            }
            else
              new String(readAllBytes(f.toPath), UTF_8)
          Right(content)
        }
        catch {
          case NonFatal(e) =>
            Left(s"Could not read (file:${f.getCanonicalPath}): ${e.getMessage}")
        }

      val res =
        if (f.exists())
          if (f.isDirectory)
            if (artifact0.url.startsWith("file:")) {

              val content =
                if (links)
                  f.listFiles()
                    .map { c =>
                      val name = c.getName
                      if (c.isDirectory)
                        name + "/"
                      else
                        name
                    }
                    .sorted
                    .mkString("\n")
                else {

                  val elements = f.listFiles()
                    .map { c =>
                      val name = c.getName
                      if (c.isDirectory)
                        name + "/"
                      else
                        name
                    }
                    .sorted
                    .map { name0 =>
                      s"""<li><a href="$name0">$name0</a></li>"""
                    }
                    .mkString

                  s"""<!DOCTYPE html>
                     |<html>
                     |<head></head>
                     |<body>
                     |<ul>
                     |$elements
                     |</ul>
                     |</body>
                     |</html>
                 """.stripMargin
                }

              Right(content)
            }
            else {
              val f0 = new File(f, ".directory")

              if (f0.exists())
                if (f0.isDirectory)
                  Left(s"Woops: ${f.getCanonicalPath} is a directory")
                else
                  read(f0)
              else
                notFound(f0)
            }
          else
            read(f)
        else
          notFound(f)

      EitherT(S.point[Either[String, String]](res))
    }
  }

  private def ensureLoggerIsInitialized[L]: EitherT[F, L, Unit] =
    EitherT[F, L, Unit] {
      S.delay {
        Right(logger.checkInitialized())
      }
    }

  def fetch: Cache.Fetch[F] =
    remoteCacheSubstitute match {
      case Some(remoteCache) =>
        remoteCache.fetch
      case None =>
        a =>
          ensureLoggerIsInitialized[String].flatMap { _ =>
            cachePolicies.tail
              .foldLeft(fetchPerPolicy(a, cachePolicies.head))(_ orElse fetchPerPolicy(a, _))
          }
    }

  override def fetchs: Seq[Cache.Fetch[F]] =
    remoteCacheSubstitute match {
      case Some(remoteCache) =>
        remoteCache.fetchs
      case None =>
        // format: off
        cachePolicies.map { p =>
          (a: Artifact) =>
            fetchPerPolicy(a, p)
        }
        // format: on
    }

  /** The cache server client this cache defers to, if any
    *
    * If the default cache is a [[RemoteCache]] (a cache server was configured via the environment
    * or Java properties) with the same location as this cache, and [[allowCacheSubstitution]] is
    * true, [[file]], [[fetch]], and [[fetchs]] go through a [[RemoteCache]] talking to that server.
    * That way, tools that create a [[FileCache]] of their own still use the cache server that users
    * asked for.
    *
    * See [[RemoteCache.substituteFor]] for the settings that [[RemoteCache]] gets from this cache.
    */
  private[cache] lazy val remoteCacheSubstitute: Option[RemoteCache[F]] =
    if (allowCacheSubstitution) RemoteCache.substituteFor(this, Cache.default)
    else None

  lazy val ec = ExecutionContext.fromExecutorService(pool)

}

object FileCache extends FileCachePlatformCompanion {

  private[coursier] def localFile0(
    url: String,
    cache: File,
    user: Option[String],
    localArtifactsShouldBeCached: Boolean
  ): File =
    CachePath.localFile(url, cache, user.orNull, localArtifactsShouldBeCached)

  private def auxiliaryFilePrefix(file: File): String =
    s".${file.getName}__"

  private[coursier] def clearAuxiliaryFiles(file: File): Unit = {
    val prefix = auxiliaryFilePrefix(file)
    val filter: FilenameFilter = new FilenameFilter {
      def accept(dir: File, name: String): Boolean =
        name.startsWith(prefix)
    }
    for (f <- file.getParentFile.listFiles(filter))
      f.delete() // check return type?
  }

  private[coursier] def auxiliaryFile(file: File, key: String): File = {
    val key0 = key match {
      case "SHA-1.computed"   => "sha1.computed"
      case "MD5.computed"     => "md5.computed"
      case "SHA-256.computed" => "sha256.computed"
      case "SHA-1"            => "sha1"
      case "MD5"              => "md5"
      case "SHA-256"          => "sha256"
      case _                  => key.toLowerCase(Locale.ROOT).filter(_ != '-')
    }
    new File(file.getParentFile, s"${auxiliaryFilePrefix(file)}$key0")
  }

  // See FileCachePlatformCompanion for the `apply` counterparts of this
  def create[F[_]]()(implicit S: Sync[F] = Task.sync): FileCache[F] =
    FileCache(CacheDefaults.location)(S)

  /** Store computed cache in a file so we don't have to recompute them over and over.
    *
    * With `recompute = true`, any digest persisted earlier is ignored: the digest is computed
    * again, and replaces the persisted one.
    */
  private def persistedDigest(
    locationCanonicalPrefix: String,
    sumType: String,
    localFile: File,
    retry: Retry,
    recompute: Boolean = false
  ): BigInteger = {
    // only store computed files within coursier cache folder
    val isInCache: Boolean =
      localFile.getCanonicalPath.startsWith(locationCanonicalPrefix)

    val digested: Array[Byte] =
      if (!isInCache)
        computeDigest(sumType, localFile, retry)
      else {
        val cacheFile     = auxiliaryFile(localFile, sumType + ".computed")
        val cacheFilePath = cacheFile.toPath

        def computeAndPersist(): Array[Byte] = {
          val bytes: Array[Byte] = computeDigest(sumType, localFile, retry)

          // Atomically write file by using a temp file in the same directory
          val tmpFile =
            File.createTempFile(cacheFile.getName, ".tmp", cacheFile.getParentFile).toPath
          try {
            Files.write(tmpFile, bytes)

            if (recompute)
              try
                retry.retry {
                  Files.move(
                    tmpFile,
                    cacheFilePath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                  )
                } {
                  case _: AccessDeniedException if Properties.isWin =>
                }
              catch {
                // On Windows, the persisted digest can't be replaced while another process
                // reads it. It's only a cache: the digest we just computed is still the right one.
                case _: AccessDeniedException if Properties.isWin =>
              }
            else
              retry.retry {
                try Files.move(tmpFile, cacheFilePath, StandardCopyOption.ATOMIC_MOVE)
                catch {
                  // In case of multiple processes/threads which all compute this digest, first thread wins
                  case _: FileAlreadyExistsException =>
                  // On Windows, replacing or racing with a just-created file can surface as
                  // AccessDeniedException rather than FileAlreadyExistsException.
                  case _: AccessDeniedException
                      if Properties.isWin && Files.exists(cacheFilePath) =>
                }
              } {
                case _: AccessDeniedException if Properties.isWin =>
              }
          }
          finally Files.deleteIfExists(tmpFile)

          bytes
        }

        if (recompute)
          computeAndPersist()
        else
          try
            retry.retry {
              Files.readAllBytes(cacheFilePath)
            } {
              case _: AccessDeniedException if Properties.isWin =>
            }
          catch {
            case _: NoSuchFileException =>
              computeAndPersist()
          }
      }

    new BigInteger(1, digested)
  }

  private def computeDigest(
    sumType: String,
    localFile: File,
    retry: Retry
  ): Array[Byte] = {
    val md = MessageDigest.getInstance(sumType)

    var is: InputStream = null
    try {
      retry.retry {
        is = Files.newInputStream(localFile.toPath)
      } {
        // For freshly created files, we may get a FileNotFoundException with
        // "(The process cannot access the file because it is being used by another process)"
        // in the exception message, meaning another process (maybe an antivirus)
        // is accessing the file in an exclusive fashion
        case _: FileNotFoundException if Properties.isWin =>
      }
      FileUtil.withContent(is, new FileUtil.UpdateDigest(md))
    }
    finally if (is != null) is.close()

    md.digest()
  }
}
