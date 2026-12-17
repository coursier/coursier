package coursier.core

import coursier.util.{EitherT, Gather, Monad}
import coursier.util.Monad.ops._
import coursier.version.{
  Latest => Latest0,
  Version => Version0,
  VersionConstraint => VersionConstraint0
}
import dataclass.data

import scala.annotation.tailrec
import scala.collection.compat.immutable.LazyList
import scala.collection.mutable

sealed abstract class ResolutionProcess extends Product with Serializable {
  def run0[F[_]](
    fetch: ResolutionProcess.Fetch0[F],
    maxIterations: Int = ResolutionProcess.defaultMaxIterations
  )(implicit
    F: Monad[F]
  ): F[Resolution] =
    if (maxIterations == 0) F.point(current)
    else {
      val maxIterations0 =
        if (maxIterations > 0) maxIterations - 1 else maxIterations

      this match {
        case done: Done =>
          F.point(done.resolution)
        case missing0: Missing =>
          ResolutionProcess.fetchAll[F](missing0.missing0, fetch).flatMap(result =>
            missing0.next0_(result).run0[F](fetch, maxIterations0)
          )
        case cont: Continue =>
          cont
            .nextNoCont
            .run0(fetch, maxIterations0)
      }
    }

  @deprecated("Use run0 instead", "2.1.25")
  def run[F[_]](
    fetch: ResolutionProcess.Fetch[F],
    maxIterations: Int = ResolutionProcess.defaultMaxIterations
  )(implicit
    F: Monad[F]
  ): F[Resolution] =
    run0[F](
      modVersions =>
        F.map(fetch(modVersions.map { case (mod, ver) => (mod, ver.asString) })) { result =>
          result.map {
            case ((mod, ver), res) =>
              ((mod, VersionConstraint0(ver)), res)
          }
        },
      maxIterations
    )

  @tailrec
  final def next_[F[_]](
    fetch: ResolutionProcess.Fetch0[F],
    fastForward: Boolean = true
  )(implicit
    F: Monad[F]
  ): F[ResolutionProcess] =
    this match {
      case _: Done =>
        F.point(this)
      case missing0: Missing =>
        ResolutionProcess.fetchAll(missing0.missing0, fetch)
          .map(result => missing0.next0_(result))
      case cont: Continue =>
        if (fastForward)
          cont.nextNoCont.next_(fetch, fastForward = fastForward)
        else
          F.point(cont.next)
    }

  @deprecated("Use next_ instead", "2.1.25")
  final def next[F[_]](
    fetch: ResolutionProcess.Fetch[F],
    fastForward: Boolean = true
  )(implicit
    F: Monad[F]
  ): F[ResolutionProcess] =
    next_[F](
      modVersions =>
        F.map(fetch(modVersions.map { case (mod, ver) => (mod, ver.asString) })) { result =>
          result.map {
            case ((mod, ver), res) =>
              ((mod, VersionConstraint0(ver)), res)
          }
        },
      fastForward
    )

  def current: Resolution
}

@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class Missing(
  missing0: Seq[(Module, VersionConstraint0)],
  current: Resolution,
  cont: Resolution => ResolutionProcess
) extends ResolutionProcess {

  @deprecated("Use missing0 instead", "2.1.25")
  def missing: Seq[(Module, String)] =
    missing0.map {
      case (mod, ver) =>
        (mod, ver.asString)
    }
  @deprecated("Use missing0 instead", "2.1.25")
  def withMissing(newMissing: Seq[(Module, String)]): Missing =
    copy(
      missing0 = newMissing.map {
        case (mod, ver) =>
          (mod, VersionConstraint0(ver))
      }
    )

  @deprecated("Use next0_ instead", "2.1.25")
  def next0(results: ResolutionProcess.MD): ResolutionProcess =
    next0_(
      results.map {
        case ((mod, ver), thing) =>
          ((mod, VersionConstraint0(ver)), thing)
      }
    )

  def next0_(results: ResolutionProcess.MD0): ResolutionProcess = {

    // projects fetched in former rounds, still waiting for their parents or imported BOMs
    val (pending, cont1) = cont match {
      case withPending: ResolutionProcess.WithPending =>
        (withPending.pending, withPending.cont)
      case other =>
        (Nil, other)
    }

    val errors = results.collect {
      case (modVer, Left(errs)) =>
        modVer -> errs
    }
    val successes = pending ++ results.collect {
      case (modVer, Right(repoProj)) =>
        modVer -> repoProj
    }

    /** Adds to the cache the projects whose parents and imported BOMs are all there, until none is
      * left or some wait for modules not fetched yet, returned on the right
      */
    def addReady(
      res: Resolution
    ): (
      Resolution,
      Seq[((Module, VersionConstraint0), (ArtifactSource, Project))],
      Set[(Module, VersionConstraint0)]
    ) = {
      val knownComplete = new mutable.HashSet[(Module, VersionConstraint0)]()

      @tailrec
      def loop(
        res: Resolution,
        candidates: Seq[((Module, VersionConstraint0), (ArtifactSource, Project))]
      ): (
        Resolution,
        Seq[((Module, VersionConstraint0), (ArtifactSource, Project))],
        Set[(Module, VersionConstraint0)]
      ) = {
        val remainingSuccesses = candidates.filter {
          case (modVer, _) =>
            !res.projectCache0.contains(modVer)
        }

        if (remainingSuccesses.isEmpty)
          (res, Nil, Set.empty)
        else {
          val depMgmtMissing0 = remainingSuccesses.map {
            case elem @ (_, (_, proj)) =>
              elem -> res.dependencyManagementMissingWithCache(proj, knownComplete)
          }

          val ready = depMgmtMissing0.collect {
            case (elem, missing) if missing.isEmpty =>
              elem
          }

          if (ready.nonEmpty) {
            val nextRes = res.addToProjectCache0(ready: _*)
            ready.foreach(elem => knownComplete += elem._1)
            val notReady = depMgmtMissing0.collect {
              case (elem, missing) if missing.nonEmpty => elem
            }
            loop(nextRes, notReady)
          }
          else {
            val remainingModVers = remainingSuccesses.map(_._1).toSet
            val depMgmtMissing =
              depMgmtMissing0.map(_._2).fold(Set.empty)(_ ++ _) -- remainingModVers

            if (depMgmtMissing.isEmpty)
              // The remaining projects only wait for each other: their parents or imported BOMs
              // form a cycle. Add one of them, to break it. Resolution later reports the
              // cycles in parent POMs as errors.
              loop(res.addToProjectCache0(remainingSuccesses.head), remainingSuccesses.tail)
            else {
              val lookahead = res.lookaheadDepMgmtMissing(remainingSuccesses, remainingModVers)
              val allMissing =
                if (lookahead.isEmpty) depMgmtMissing
                else depMgmtMissing ++ lookahead
              (res, remainingSuccesses, allMissing)
            }
          }
        }
      }

      loop(res, successes)
    }

    def cont0(res: Resolution): ResolutionProcess = {
      val (res0, remainingSuccesses, depMgmtMissing) = addReady(res)
      if (depMgmtMissing.isEmpty)
        Continue(res0, cont1)
      else
        Missing(
          depMgmtMissing.toSeq,
          res0,
          new ResolutionProcess.WithPending(remainingSuccesses, cont1, cont0)
        )
    }

    val current0 = current.addToErrorCache0(errors)

    cont0(current0)
  }

}

@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class Continue(
  current: Resolution,
  cont: Resolution => ResolutionProcess
) extends ResolutionProcess {

  def next: ResolutionProcess = cont(current)

  @tailrec final def nextNoCont: ResolutionProcess =
    next match {
      case nextCont: Continue => nextCont.nextNoCont
      case other              => other
    }

}

@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class Done(resolution: Resolution) extends ResolutionProcess {

  def current: Resolution = resolution
}

object ResolutionProcess {

  @deprecated("Use ResolutionProcess.MD0 instead", "2.1.25")
  type MD = Seq[(
    (Module, String),
    Either[Seq[String], (ArtifactSource, Project)]
  )]

  @deprecated("Use ResolutionProcess.Fetch0 instead", "2.1.25")
  type Fetch[F[_]] = Seq[(Module, String)] => F[MD]

  type MD0 = Seq[(
    (Module, VersionConstraint0),
    Either[Seq[String], (ArtifactSource, Project)]
  )]

  type Fetch0[F[_]] = Seq[(Module, VersionConstraint0)] => F[MD0]

  /** Try to find `module` among `repositories`.
    *
    * Look at `repositories` from the left, one-by-one, and stop at first success. Else, return all
    * errors, in the same order.
    *
    * The `version` field of the returned `Project` in case of success may not be equal to the
    * provided one, in case the latter is not a specific version (e.g. version interval). Which
    * version get chosen depends on the repository implementation.
    */
  def fetchOne[F[_]](
    repositories: Seq[Repository],
    module: Module,
    version: VersionConstraint0,
    fetch: Repository.Fetch[F],
    fetchs: Seq[Repository.Fetch[F]]
  )(implicit
    F: Gather[F]
  ): EitherT[F, Seq[String], (ArtifactSource, Project)] =
    version.latest match {
      case Some(Latest0.Integration) =>

        val lookups = {
          val f: Repository.Fetch[F] = { a =>
            fetchs.foldLeft(fetch(a))((acc, f) => acc.leftFlatMap(_ => f(a)))
          }
          F.gather(repositories.map(_.versions(module, f).run))
        }

        def versionOrError(results: Seq[Either[String, (Versions, String)]])
          : Either[Seq[String], (Version0, Repository)] = {
          // FIXME We're sometimes trapping errors here (left elements in results)
          val found = results.zip(repositories)
            .collect {
              case (Right((v, _)), repo) =>
                (v.latest(Latest0.Integration), repo)
            }
            .collect {
              case (Some(v), repo) =>
                (v, repo)
            }
          if (found.isEmpty)
            Left(
              results.map {
                case Left(e) => e
                case Right((_, listingUrl)) =>
                  s"No latest ${Latest0.Integration.name} version found in $listingUrl"
              }
            )
          else {
            val (selectedVer, repo) = found.maxBy(_._1)
            if (version.interval.contains(selectedVer))
              Right((selectedVer, repo))
            else
              Left(
                results.map {
                  case Left(e) => e
                  case Right((v, listingUrl)) =>
                    v.latest(Latest0.Integration) match {
                      case None =>
                        s"No latest ${Latest0.Integration.name} version found in $listingUrl"
                      case Some(v0) =>
                        if (v0.repr == selectedVer.repr)
                          s"Latest ${Latest0.Integration.name} $v0 from $listingUrl not in ${version.interval.repr}"
                        else
                          s"Latest ${Latest0.Integration.name} $v0 from $listingUrl not retained"
                    }
                }
              )
          }
        }

        def getLatest(v: Version0, repo: Repository, fetch: Repository.Fetch[F]) =
          repo
            .find0(module, v, fetch)
            .leftMap(err => repositories.map(r => if (r == repo) err else "")) // kind of meh

        EitherT[F, Seq[String], (ArtifactSource, Project)] {
          lookups.flatMap { results =>
            EitherT(F.point(versionOrError(results))).flatMap {
              case (v, repo) =>
                fetchs.foldLeft(getLatest(v, repo, fetch))(_ orElse getLatest(v, repo, _))
            }.run
          }
        }

      case _ =>

        def get(fetch: Repository.Fetch[F]): EitherT[F, Seq[String], (ArtifactSource, Project)] =
          EitherT {
            repositories
              .foldLeft[F[Either[Seq[String], (ArtifactSource, Project)]]](F.point(Left(Nil))) {
                case (acc, repo) =>
                  acc.flatMap {
                    case Left(errors) =>
                      repo
                        .findFromVersionConstraint(module, version, fetch)
                        .run
                        .map(_.left.map(error => error +: errors))
                    case res @ Right(_) =>
                      F.point(res)
                  }
              }
              .map(_.left.map(_.reverse))
          }

        fetchs.foldLeft(get(fetch))(_ orElse get(_))
    }

  def fetchOne[F[_]](
    repositories: Seq[Repository],
    module: Module,
    version: String,
    fetch: Repository.Fetch[F],
    fetchs: Seq[Repository.Fetch[F]]
  )(implicit
    F: Gather[F]
  ): EitherT[F, Seq[String], (ArtifactSource, Project)] =
    fetchOne(
      repositories,
      module,
      VersionConstraint0(version),
      fetch,
      fetchs
    )(F)

  def fetch0[F[_]](
    repositories: Seq[Repository],
    fetch: Repository.Fetch[F],
    fetchs: Seq[Repository.Fetch[F]] = Nil
  )(implicit
    F: Gather[F]
  ): Fetch0[F] =
    modVers =>
      F.gather {
        modVers.map {
          case (module, version) =>
            fetchOne(repositories, module, version, fetch, fetchs).run.map(d =>
              (module, version) -> d
            )
        }
      }.map(_.toSeq)

  @deprecated("Use fetch0 instead", "2.1.25")
  def fetch[F[_]](
    repositories: Seq[Repository],
    fetch: Repository.Fetch[F],
    fetchs: Seq[Repository.Fetch[F]] = Nil
  )(implicit
    F: Gather[F]
  ): Fetch[F] = {
    val f = fetch0(repositories, fetch, fetchs)
    modVers =>
      val modVers0 = modVers.map {
        case (mod, ver) =>
          (mod, VersionConstraint0(ver))
      }
      F.map(f(modVers0)) { l =>
        l.map {
          case ((mod, ver), value) =>
            ((mod, ver.asString), value)
        }
      }
  }

  def defaultMaxIterations: Int = 100

  /** Continuation of a [[Missing]], keeping the projects already fetched that wait for the missing
    * ones
    *
    * Passing these projects along, rather than fetching them again, ensures projects whose parents
    * or imported BOMs form a cycle don't make resolution fetch them over and over again.
    */
  private[core] final class WithPending(
    val pending: Seq[((Module, VersionConstraint0), (ArtifactSource, Project))],
    val cont: Resolution => ResolutionProcess,
    fallback: Resolution => ResolutionProcess
  ) extends (Resolution => ResolutionProcess) {
    def apply(res: Resolution): ResolutionProcess =
      fallback(res)
  }

  def apply(resolution: Resolution): ResolutionProcess = {
    val (resolution0, isDone) = resolution.nextIfNoMissingWithDone

    if (isDone)
      Done(resolution0)
    else
      Missing(resolution0.missingFromCache.toSeq, resolution0, apply)
  }

  private[coursier] def fetchAll[F[_]](
    modVers: Seq[(Module, VersionConstraint0)],
    fetch: ResolutionProcess.Fetch0[F]
  )(implicit
    F: Monad[F]
  ): F[Vector[((Module, VersionConstraint0), Either[Seq[String], (ArtifactSource, Project)])]] = {

    def uniqueModules(modVers: Seq[(Module, VersionConstraint0)])
      : LazyList[Seq[(Module, VersionConstraint0)]] = {

      val res = modVers.groupBy(_._1).toSeq.map(_._2).map {
        case Seq(v) => (v, Nil)
        case Seq()  => sys.error("Cannot happen")
        case v =>
          val res = v.maxBy(_._2)
          (res, v.filter(_ != res))
      }

      val other = res.flatMap(_._2)

      if (other.isEmpty)
        LazyList(modVers)
      else {
        val missing0 = res.map(_._1)
        missing0 #:: uniqueModules(other)
      }
    }

    uniqueModules(modVers)
      .toVector
      .foldLeft(F.point(
        Vector.empty[((Module, VersionConstraint0), Either[Seq[String], (ArtifactSource, Project)])]
      )) {
        (acc, l) =>
          for {
            v <- acc
            e <- fetch(l)
          } yield v ++ e
      }
  }

}
