package coursier

import java.io.File
import java.lang.{Boolean => JBoolean}

import coursier.cache.{ArtifactError, Cache}
import coursier.core._
import coursier.error.FetchError
import coursier.maven.{MavenRepositoryInternal, MavenRepositoryLike}
import coursier.util.{Artifact, Sync, Task}
import coursier.util.Monad.ops._

import scala.collection.compat._
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}
import dataclass.{data, since}

@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class Artifacts[F[_]](
  cache: Cache[F],
  resolutions: Seq[Resolution] = Nil,
  classifiers: Set[Classifier] = Set.empty,
  mainArtifactsOpt: Option[Boolean] = None,
  artifactTypesOpt: Option[Set[Type]] = None,
  otherCaches: Seq[Cache[F]] = Nil,
  extraArtifactsSeq: Seq[Seq[(Dependency, Publication, Artifact)] => Seq[Artifact]] = Nil,
  classpathOrder: Boolean = true,
  @since
  // format: off
  transformArtifacts:
    Seq[Seq[(Dependency, Publication, Artifact)] =>
      Seq[(Dependency, Publication, Artifact)]] =
    Nil,
  @since
  // format: off
  transformArtifacts0:
    Seq[Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] =>
      Seq[(Dependency, Either[VariantPublication, Publication], Artifact)]] =
    Nil,
  extraArtifactsSeq0: Seq[Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] => Seq[Artifact]] = Nil,
  @since
  attributes: Seq[VariantSelector.AttributesBased] = Nil
  // format: on
)(implicit
  sync: Sync[F]
) {

  private def S = sync

  private def extraArtifacts
    : Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] => Seq[Artifact] =
    l =>
      extraArtifactsSeq0.flatMap(_(l)) ++ {
        if (extraArtifactsSeq.isEmpty) Nil
        else if (l.exists(_._2.isLeft))
          sys.error(
            "Cannot use deprecated Artifacts.transformArtifacts along with Gradle Module variants"
          )
        else {
          val l0 = l.collect {
            case (dep, Right(pub), art) =>
              (dep, pub, art)
          }
          extraArtifactsSeq.flatMap(_(l0))
        }
      }

  def withResolution(resolution: Resolution): Artifacts[F] =
    copy(resolutions = Seq(resolution))
  def withMainArtifacts(mainArtifacts: JBoolean): Artifacts[F] =
    copy(mainArtifactsOpt = Option(mainArtifacts).map(x => x))
  def withArtifactTypes(artifactTypes: Set[Type]): Artifacts[F] =
    copy(artifactTypesOpt = Option(artifactTypes))

  def addExtraArtifacts(
    f: Seq[(Dependency, Publication, Artifact)] => Seq[Artifact]
  ): Artifacts[F] =
    copy(extraArtifactsSeq = extraArtifactsSeq :+ f)
  def noExtraArtifacts(): Artifacts[F] =
    copy(extraArtifactsSeq = Nil)
  def withExtraArtifacts(
    l: Seq[Seq[(Dependency, Publication, Artifact)] => Seq[Artifact]]
  ): Artifacts[F] =
    copy(extraArtifactsSeq = l)
  def addTransformArtifacts(
    f: Seq[(Dependency, Publication, Artifact)] => Seq[(Dependency, Publication, Artifact)]
  ): Artifacts[F] =
    copy(transformArtifacts = transformArtifacts :+ f)
  def addTransformArtifacts0(
    f: Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] => Seq[(
      Dependency,
      Either[VariantPublication, Publication],
      Artifact
    )]
  ): Artifacts[F] =
    copy(transformArtifacts0 = transformArtifacts0 :+ f)

  def io: F[Seq[(Artifact, File)]] =
    ioResult.map(_.artifacts)

  def ioResult: F[Artifacts.Result] = {

    val transformArtifactsFunc  = Function.chain(transformArtifacts)
    val transformArtifactsFunc0 = Function.chain(transformArtifacts0)
    val finalTransformArtifactsFunc: Seq[(
      Dependency,
      Either[VariantPublication, Publication],
      Artifact
    )] => Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] = {
      seq =>
        if (transformArtifacts.nonEmpty && seq.exists(_._2.isLeft))
          sys.error(
            "Cannot use deprecated Artifacts.transformArtifacts along with Gradle Module variants"
          )
        val seq0 =
          if (transformArtifacts.isEmpty) seq
          else
            transformArtifactsFunc(
              seq.collect {
                case (dep, Right(pub), art) =>
                  (dep, pub, art)
              }
            ).map {
              case (dep, pub, art) =>
                (dep, Right(pub), art)
            }
        transformArtifactsFunc0(seq0)
    }
    val a = finalTransformArtifactsFunc {
      resolutions
        .flatMap { r =>
          Artifacts.artifacts0(
            r,
            classifiers,
            attributes,
            mainArtifactsOpt,
            artifactTypesOpt,
            classpathOrder
          )
        }
    }

    val byArtifact = a
      .map {
        case (d, p, a) => (a, (d, p))
      }
      .groupBy(_._1)
      .view
      .mapValues(_.map(_._2).distinct)
      .toMap

    def fallbacks(artifact: Artifact): Seq[Artifact] =
      (for {
        (dep, publication) <- byArtifact.getOrElse(artifact, Nil)
        pub                <- publication.toOption.toSeq
        if pub.classifier == Classifier.sources || pub.classifier == Classifier.javadoc
        resolution <- resolutions
        (source, project) <- resolution.projectCache0.get(dep.moduleVersionConstraint).collect {
          case (m: MavenRepositoryLike, p) => (m, p)
        }.toSeq
        if !MavenRepositoryInternal.isSnapshot(project.actualVersion0)
        // artifacts0 sets the requested classifier on dep. Ask for it as an optional extra again.
        base      = dep.copy(publication = Publication.empty)
        requested = Some(Seq(pub.classifier))
        if source.artifacts(base, project, requested).contains(pub -> artifact)
        repo <- resolution.repositories.collect { case m: MavenRepositoryLike if m != source => m }
        (p, candidate) <- repo.artifacts(base, project, requested)
        if p == pub && candidate.url != artifact.url
      } yield candidate).distinct

    val allArtifacts = (a.map(_._3) ++ extraArtifacts(a)).distinct
    val res          = Artifacts.fetchWithFallbacks(allArtifacts, cache, otherCaches, fallbacks)(S)

    res.map { files =>
      val l0 = allArtifacts.map { original =>
        val (a, f) = files.get(original) match {
          case Some((actual, file)) => (actual, Some(file))
          case None                 => (original, None)
        }
        byArtifact.get(original) match {
          case None =>
            (Nil, Seq((a, f)))
          case Some(depPubs) =>
            val l = depPubs.map {
              case (d, p) => (d, p, a, f)
            }
            (l, Nil)
        }
      }

      Artifacts.Result(l0.flatMap(_._1), l0.flatMap(_._2))
    }
  }

}

object Artifacts {

  def apply(): Artifacts[Task] =
    new Artifacts(Cache.default)

  @data(
    deprecatedSetters = true,
    deprecatedSettersMessage = "Use copy instead",
    deprecatedSettersSince = "2.1.25"
  ) case class Result(
    fullDetailedArtifacts0: Seq[(
      Dependency,
      Either[VariantPublication, Publication],
      Artifact,
      Option[File]
    )],
    fullExtraArtifacts: Seq[(Artifact, Option[File])]
  ) {

    @deprecated("Use fullDetailedArtifacts0 instead", "2.1.25")
    def fullDetailedArtifacts: Seq[(
      Dependency,
      Publication,
      Artifact,
      Option[File]
    )] =
      fullDetailedArtifacts0.map {
        case (dep, Right(pub), art, fOpt) =>
          (dep, pub, art, fOpt)
        case (_, Left(_), _, _) =>
          sys.error("Deprecated method doesn't support Gradle Module variants")
      }
    @deprecated("Use withFullDetailedArtifacts0 instead", "2.1.25")
    def withFullDetailedArtifacts(artifacts: Seq[(
      Dependency,
      Publication,
      Artifact,
      Option[File]
    )]): Result =
      copy(
        fullDetailedArtifacts0 = artifacts.map {
          case (dep, pub, art, fOpt) =>
            (dep, Right(pub), art, fOpt)
        }
      )

    def artifacts: Seq[(Artifact, File)] =
      fullArtifacts
        .collect {
          case (art, Some(file)) =>
            (art, file)
        }

    def detailedArtifacts0
      : Seq[(Dependency, Either[VariantPublication, Publication], Artifact, File)] =
      fullDetailedArtifacts0
        .collect {
          case (dep, pub, art, Some(file)) =>
            (dep, pub, art, file)
        }
        .distinct

    @deprecated("Use detailedArtifacts0 instead", "2.1.25")
    def detailedArtifacts
      : Seq[(Dependency, Publication, Artifact, File)] =
      detailedArtifacts0.map {
        case (dep, Right(pub), art, fOpt) =>
          (dep, pub, art, fOpt)
        case (_, Left(_), _, _) =>
          sys.error("Deprecated method doesn't support Gradle Module variants")
      }

    def extraArtifacts: Seq[(Artifact, File)] =
      fullExtraArtifacts.collect {
        case (art, Some(file)) =>
          (art, file)
      }

    def files: Seq[File] =
      fullArtifacts
        .flatMap(_._2.toSeq)
        .distinct

    def fullArtifacts: Seq[(Artifact, Option[File])] = {
      val artifacts = fullDetailedArtifacts0.map { case (_, _, a, f) => (a, f) } ++
        fullExtraArtifacts
      artifacts.distinct
    }

    @deprecated("Use withFullDetailedArtifacts instead", "2.0.0-RC6-15")
    def withDetailedArtifacts(
      detailedArtifacts: Seq[(Dependency, Publication, Artifact, File)]
    ): Result =
      copy(fullDetailedArtifacts0 = detailedArtifacts.map { case (dep, pub, art, file) =>
        (dep, Right(pub), art, Some(file))
      })
    @deprecated("Use withFullExtraArtifacts instead", "2.0.0-RC6-15")
    def withExtraArtifacts(extraArtifacts: Seq[(Artifact, File)]): Result =
      copy(fullExtraArtifacts = extraArtifacts.map { case (art, file) => (art, Some(file)) })
  }

  implicit class ArtifactsTaskOps(private val artifacts: Artifacts[Task]) extends AnyVal {

    def future()(implicit
      ec: ExecutionContext = artifacts.cache.ec
    ): Future[Seq[(Artifact, File)]] =
      artifacts.io.future()

    def either()(implicit
      ec: ExecutionContext = artifacts.cache.ec
    ): Either[FetchError, Seq[(Artifact, File)]] = {

      val f = artifacts
        .io
        .map(Right(_))
        .handle { case ex: FetchError => Left(ex) }
        .future()

      Await.result(f, Duration.Inf)
    }

    def run()(implicit ec: ExecutionContext = artifacts.cache.ec): Seq[(Artifact, File)] = {
      val f = artifacts.io.future()
      Await.result(f, Duration.Inf)
    }

    def futureResult()(implicit ec: ExecutionContext = artifacts.cache.ec): Future[Result] =
      artifacts.ioResult.future()

    def eitherResult()(implicit
      ec: ExecutionContext = artifacts.cache.ec
    ): Either[FetchError, Result] = {

      val f = artifacts
        .ioResult
        .map(Right(_))
        .handle { case ex: FetchError => Left(ex) }
        .future()

      Await.result(f, Duration.Inf)
    }

    def runResult()(implicit ec: ExecutionContext = artifacts.cache.ec): Result = {
      val f = artifacts.ioResult.future()
      Await.result(f, Duration.Inf)
    }

  }

  def defaultTypes(
    classifiers: Set[Classifier] = Set.empty,
    mainArtifactsOpt: Option[Boolean] = None
  ): Set[Type] = {

    val mainArtifacts0 = mainArtifactsOpt.getOrElse(classifiers.isEmpty)

    val fromMainArtifacts =
      if (mainArtifacts0)
        coursier.core.Resolution.defaultTypes
      else
        Set.empty[Type]

    val fromClassifiers = classifiers.flatMap {
      case Classifier.sources => Set(Type.source)
      case Classifier.javadoc => Set(Type.doc)
      case _                  => Set.empty[Type]
    }

    fromMainArtifacts ++ fromClassifiers
  }

  @deprecated("Use artifacts0 instead", "2.1.25")
  def artifacts(
    resolution: Resolution,
    classifiers: Set[Classifier],
    mainArtifactsOpt: Option[Boolean],
    artifactTypesOpt: Option[Set[Type]],
    classpathOrder: Boolean
  ): Seq[(Dependency, Publication, Artifact)] =
    artifacts0(
      resolution,
      classifiers,
      Nil,
      mainArtifactsOpt,
      artifactTypesOpt,
      classpathOrder
    ).collect {
      case (dep, Right(pub), art) =>
        (dep, pub, art)
    }

  def artifacts0(
    resolution: Resolution,
    classifiers: Set[Classifier],
    attributes: Seq[VariantSelector.AttributesBased],
    mainArtifactsOpt: Option[Boolean],
    artifactTypesOpt: Option[Set[Type]],
    classpathOrder: Boolean
  ): Seq[(Dependency, Either[VariantPublication, Publication], Artifact)] = {

    val mainArtifacts0 = mainArtifactsOpt.getOrElse {
      classifiers.isEmpty && attributes.isEmpty
    }

    val artifactTypes0 = artifactTypesOpt.getOrElse {
      defaultTypes(classifiers, mainArtifactsOpt)
    }

    val main =
      if (mainArtifacts0)
        resolution.dependencyArtifacts0(None, None, classpathOrder = classpathOrder)
      else
        Nil

    val classifiersArtifacts =
      if (classifiers.isEmpty || attributes.nonEmpty)
        Nil
      else
        resolution.dependencyArtifacts0(Some(classifiers.toSeq), None, classpathOrder)

    val attributesArtifacts =
      if (attributes.isEmpty)
        Nil
      else
        attributes.flatMap { attr =>
          resolution.dependencyArtifacts0(
            Some(classifiers.toSeq).filter(_.nonEmpty),
            Some(attr),
            classpathOrder
          )
        }

    val artifacts = (main ++ classifiersArtifacts ++ attributesArtifacts).map {
      case (dep, pub0 @ Right(pub), artifact) =>
        (dep.withAttributes(dep.attributes.copy(classifier = pub.classifier)), pub0, artifact)
      case (dep, pub0, artifact) =>
        (dep, pub0, artifact)
    }

    if (artifactTypes0(Type.all))
      artifacts
    else
      artifacts.filter {
        case (_, Left(_), _) =>
          true // ???
        case (_, Right(pub), _) =>
          artifactTypes0(pub.`type`)
      }
  }

  // Some artifacts may have the same URL. The progress bar logger rejects downloading the same URL twice in parallel
  // (so that we don't display 2 or more progress bars for a single download).
  // To circumvent that, we group the artifacts so that the URLs are unique in each group, then only
  // download the artifacts of each group in parallel.
  private[coursier] def groupArtifacts(artifacts: Seq[Artifact]): Seq[Seq[Artifact]] =
    artifacts
      .groupBy(_.url)
      .iterator
      .flatMap(_._2.zipWithIndex.iterator)
      .toVector
      .groupBy(_._2)
      .view
      .mapValues(_.map(_._1))
      .toVector
      .sortBy(_._1)
      .map(_._2)

  private[coursier] def fetchArtifacts[F[_]](
    artifacts: Seq[Artifact],
    cache: Cache[F],
    otherCaches: Cache[F]*
  )(implicit
    S: Sync[F]
  ): F[Seq[(Artifact, Option[File])]] =
    fetchFiles(artifacts, cache, otherCaches).map { files =>
      artifacts.map(a => a -> files(a).toOption)
    }

  private def fetchWithFallbacks[F[_]](
    artifacts: Seq[Artifact],
    cache: Cache[F],
    otherCaches: Seq[Cache[F]],
    fallbacks: Artifact => Seq[Artifact]
  )(implicit S: Sync[F]): F[Map[Artifact, (Artifact, File)]] = {
    // Keep the original key for dependency associations, but report the URL we fetched.
    def loop(
      pending: Seq[(Artifact, Artifact)],
      remaining: Artifact => Seq[Artifact]
    ): F[Map[Artifact, (Artifact, File)]] =
      fetchFiles(pending.map(_._2).distinct, cache, otherCaches).flatMap { files =>
        val found = pending.flatMap { case (original, current) =>
          files(current).toOption.map(file => original -> (current, file))
        }.toMap
        val retries = pending.collect {
          case (original, current) if files(current).left.exists(_.notFound) =>
            original -> remaining(original)
        }.filter(_._2.nonEmpty)

        if (retries.isEmpty) S.point(found)
        else {
          val next = retries.map { case (original, candidates) => original -> candidates.head }
          val rest = retries.toMap
          loop(next, original => rest(original).tail).map(found ++ _)
        }
      }

    loop(artifacts.map(a => a -> a), fallbacks)
  }

  private def fetchFiles[F[_]](
    artifacts: Seq[Artifact],
    cache: Cache[F],
    otherCaches: Seq[Cache[F]]
  )(implicit S: Sync[F]): F[Map[Artifact, Either[ArtifactError, File]]] = {
    val groupedArtifacts = groupArtifacts(artifacts)

    val tasks = groupedArtifacts.map { l =>
      val tasks0 = l.map { artifact =>
        val file0 = cache.file(artifact)
        file0.run.map(artifact.->)
      }
      S.gather(tasks0)
    }

    // sequential accumulation (we don't have higher level libraries to ease that here…)
    val gathered =
      tasks.foldLeft(S.point(Seq.empty[(Artifact, Either[ArtifactError, File])])) { (acc, f) =>
        for {
          l  <- acc
          l0 <- f
        } yield l ++ l0
      }

    val loggerOpt = cache.loggerOpt

    val task = loggerOpt match {
      case None         => gathered
      case Some(logger) => logger.using(gathered)
    }

    task.flatMap { results =>
      val failures = results.collect { case (a, Left(err)) => (a, err) }
      if (otherCaches.nonEmpty && failures.nonEmpty)
        fetchFiles(failures.map(_._1), otherCaches.head, otherCaches.tail)
          .map(results.toMap ++ _)
      else {
        val errors = failures.filterNot { case (a, err) =>
          a.optional && (err.notFound || err.forbidden)
        }
        if (errors.isEmpty) S.point(results.toMap)
        else S.fromAttempt(Left(new FetchError.DownloadingArtifacts(errors)))
      }
    }
  }

}
