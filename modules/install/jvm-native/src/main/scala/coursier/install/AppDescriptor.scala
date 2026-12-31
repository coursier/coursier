package coursier.install

import dataclass.{data, since}

import java.io.File

import coursier.cache.{Cache, CacheLogger}
import coursier.core.{Classifier, Dependency, Module, Repository, Resolution, Type}
import coursier.Fetch
import coursier.params.{Mirror, ResolutionParams}
import coursier.parse.{JavaOrScalaDependency, JavaOrScalaModule}
import coursier.util.{Artifact, Task}
import coursier.util.StringInterpolators._
import coursier.version.{Latest, Version, VersionConstraint, VersionParse}
@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class AppDescriptor(
  repositories: Seq[Repository] = Nil,
  dependencies: Seq[JavaOrScalaDependency] = Nil,
  sharedDependencies: Seq[JavaOrScalaModule] = Nil,
  launcherType: LauncherType = LauncherType.Bootstrap,
  classifiers: Set[Classifier] = Set.empty,
  mainArtifacts: Boolean = true,
  artifactTypes: Set[Type] = Set.empty,
  mainClass: Option[String] = None,
  defaultMainClass: Option[String] = None,
  javaOptions: Seq[String] = Nil,
  javaProperties: Seq[(String, String)] = Nil,
  scalaVersionOpt: Option[String] = None,
  nameOpt: Option[String] = None,
  graalvmOptions: Option[AppDescriptor.GraalvmOptions] = None,
  @since
  prebuiltLauncher: Option[String] = None,
  @since
  jvmOptionFile: Option[String] = None,
  @since
  prebuiltBinaries: Map[String, String] = Map.empty,
  @since
  jna: List[String] = Nil,
  @since
  versionOverrides: Seq[VersionOverride] = Nil
) {
  def overrideVersion(ver: String): AppDescriptor = {
    val overriddenDesc = VersionParse.version(ver)
      .flatMap { version =>
        versionOverrides.find(_.versionRange0.contains(version))
      }
      .map { versionOverride =>
        copy(
          repositories = versionOverride.repositories.getOrElse(repositories),
          dependencies = versionOverride.dependencies.getOrElse(dependencies),
          sharedDependencies =
            versionOverride.sharedDependencies.getOrElse(sharedDependencies),
          mainClass =
            versionOverride.mainClass
              .map(mc => if (mc.isEmpty) None else Some(mc))
              .getOrElse(mainClass),
          defaultMainClass =
            versionOverride.defaultMainClass
              .map(dmc => if (dmc.isEmpty) None else Some(dmc))
              .getOrElse(defaultMainClass),
          javaProperties = versionOverride.javaProperties.getOrElse(javaProperties),
          prebuiltLauncher =
            versionOverride.prebuiltLauncher
              .map(l => if (l.isEmpty) None else Some(l))
              .getOrElse(prebuiltLauncher),
          prebuiltBinaries =
            versionOverride.prebuiltBinaries
              .getOrElse(prebuiltBinaries),
          launcherType =
            versionOverride.launcherType
              .getOrElse(launcherType)
        )
      }
      .getOrElse(this)
    val deps = overriddenDesc.dependencies
    overriddenDesc.copy(
      dependencies =
        if (deps.isEmpty)
          deps
        else {
          val dep =
            deps.head.withUnderlyingDependency(_.copy(versionConstraint = VersionConstraint(ver)))
          dep +: deps.tail
        }
    )
  }

  def mainVersionOpt: Option[VersionConstraint] =
    dependencies.headOption.map(_.versionConstraint)

  def artifacts(
    cache: Cache[Task],
    verbosity: Int
  ): AppArtifacts = {

    // FIXME A bit of duplication with retainedMainVersion above
    val platformOpt = launcherType match {
      case LauncherType.ScalaNative => Some(ScalaPlatform.Native)
      case _                        => None
    }

    val (scalaVersionOpt, platformSuffixOpt, deps) = processDependencies(
      cache,
      platformOpt,
      verbosity
    ) match {
      case Left(err) => throw new Exception(err)
      case Right(t)  => t
    }

    val scalaVersion = scalaVersionOpt.getOrElse {
      // shouldn't matter, we should only have Java dependencies in that case
      VersionConstraint(scala.util.Properties.versionNumberString)
    }

    val hasFullCrossVersionDeps = dependencies.exists {
      case s: JavaOrScalaDependency.ScalaDependency => s.fullCrossVersion
      case _                                        => false
    }

    val resolutionParams = ResolutionParams()
      .copy(scalaVersionOpt0 = scalaVersionOpt.filter(_ => hasFullCrossVersionDeps))

    val res: Fetch.Result = Fetch()
      .withDependencies(deps)
      .withRepositories(repositories)
      .withResolutionParams(resolutionParams)
      .withCache(cache)
      .withMainArtifacts(mainArtifacts)
      .withClassifiers(classifiers)
      .withArtifactTypes(artifactTypes)
      .ioResult
      .unsafeRun(wrapExceptions = true)(cache.ec)

    val extraProperties0 = extraProperties(res.resolution)

    if (verbosity >= 2) {
      System.err.println(s"Got ${res.artifacts.length} artifacts:")
      for (f <- res.artifacts.map(_._2.toString).sorted)
        System.err.println(s"  $f")
    }

    assert(res.extraArtifacts.isEmpty)

    val shared =
      if (sharedDependencies.isEmpty)
        List.empty[(Artifact, File)]
      else {
        val artifactMap = res.artifacts.toMap
        val subRes = res.resolution.subset0(
          sharedDependencies.map { m =>
            val module = m.module(scalaVersion.asString)
            val ver = res.resolution.retainedVersions
              .get(module)
              .map(VersionConstraint.fromVersion(_))
              .getOrElse(AppDescriptor.placeholder)
            Dependency(module, ver)
          }
        ) match {
          case Left(ex)    => throw new Exception(ex)
          case Right(res0) => res0
        }
        val l = coursier.Artifacts.artifacts0(
          subRes,
          classifiers,
          Nil,
          Some(mainArtifacts),
          Some(artifactTypes),
          classpathOrder = true
        ).map(_._3)
        l.map { a =>
          val f = artifactMap.get(a) match {
            case Some(f0) => f0
            case None =>
              ???
          }
          a -> f
        }
      }

    AppArtifacts(res, shared, extraProperties0, platformSuffixOpt)
  }

  def processDependencies(
    cache: Cache[Task],
    platformOpt: Option[ScalaPlatform],
    verbosity: Int
  ): Either[
    AppArtifacts.AppArtifactsException,
    (Option[VersionConstraint], Option[String], Seq[Dependency])
  ] =
    processDependencies(cache, platformOpt, verbosity, coursier.Resolve.defaultMirrors)

  /** Settles on a Scala version (and platform suffix) for the dependencies
    *
    * @param mirrors
    *   mirrors to apply to [[repositories]] when listing the available Scala versions, so that the
    *   listing goes through the same repositories as the resolution
    */
  def processDependencies(
    cache: Cache[Task],
    platformOpt: Option[ScalaPlatform],
    verbosity: Int,
    mirrors: Seq[Mirror]
  ): Either[
    AppArtifacts.AppArtifactsException,
    (Option[VersionConstraint], Option[String], Seq[Dependency])
  ] = {

    val repositories = Mirror.replace(this.repositories, mirrors)

    val constraintOpt = scalaVersionOpt.map(VersionParse.versionConstraint)

    val t = {
      val onlyJavaDeps = dependencies.forall {
        case _: JavaOrScalaDependency.JavaDependency  => true
        case _: JavaOrScalaDependency.ScalaDependency => false
      }
      val hasPlatformDeps = dependencies.forall {
        case _: JavaOrScalaDependency.JavaDependency  => false
        case s: JavaOrScalaDependency.ScalaDependency => s.withPlatformSuffix
      }
      val platformOpt0 = platformOpt.filter(_ => hasPlatformDeps)
      if (onlyJavaDeps)
        Right((None, None))
      else {
        def scalaDeps = dependencies.collect {
          case s: JavaOrScalaDependency.ScalaDependency =>
            s
        }
        def toException[T](
          res: Either[AppDescriptor.ListingErrors, Option[T]]
        ): Either[AppArtifacts.AppArtifactsException, T] =
          res match {
            case Left(err) =>
              Left(new AppArtifacts.CannotListScalaVersions(scalaDeps, err.versionsOf, err.errors))
            case Right(None)    => Left(new AppArtifacts.ScalaDependenciesNotFound(scalaDeps))
            case Right(Some(t)) => Right(t)
          }
        platformOpt0 match {
          case Some(platform) =>
            toException(
              AppDescriptor.dependenciesMaxScalaVersionAndPlatform(
                cache,
                repositories,
                dependencies,
                constraintOpt,
                verbosity,
                platform
              )
            ).map { case (v, p) => (Some(v), Some(platform.suffix(p))) }
          case None =>
            scalaVersionOpt match {
              case Some(v)
                  if v.split('.').length >= 3 && constraintOpt.forall(_.preferred.nonEmpty) =>
                Right((Some(v), None))
              case _ =>
                toException(
                  AppDescriptor.dependenciesMaxScalaVersion(
                    cache,
                    repositories,
                    dependencies,
                    constraintOpt,
                    verbosity
                  )
                ).map(v => (Some(v), None))
            }
        }
      }
    }

    t.map {
      case (scalaVersionOpt, pfVerOpt) =>
        val l = dependencies
          .map(
            pfVerOpt.fold[JavaOrScalaDependency => JavaOrScalaDependency](identity)(pfVer =>
              _.withPlatform(pfVer)
            )
          )
          // if scalaVersionOpt is empty, we should only have Java dependencies
          .map(_.dependency(scalaVersionOpt.getOrElse("")))

        (scalaVersionOpt.map(VersionConstraint(_)), pfVerOpt, l)
    }
  }

  // TODO Change return type to Task[Option[String]] (and don't call unsafeRun via Resolve.run())
  def candidateMainVersions(
    cache: Cache[Task],
    verbosity: Int
  ): Iterator[Version] = {

    // FIXME A bit of duplication with apply below
    val platformOpt = launcherType match {
      case LauncherType.ScalaNative => Some(ScalaPlatform.Native)
      case _                        => None
    }

    val (scalaVersionOpt, _, deps) = processDependencies(
      cache,
      platformOpt,
      verbosity
    ) match {
      case Left(err) => throw new Exception(err)
      case Right(t)  => t
    }

    if (deps.isEmpty)
      Iterator.empty
    else {

      def versions() = coursier.Versions()
        .withModule(deps.head.module)
        .copy(
          repositories = repositories,
          cache = cache,
          mirrorConfFiles = Nil,
          mirrors = coursier.Resolve.defaultMirrors
        )
        .result()
        .unsafeRun(wrapExceptions = true)(cache.ec)
        .versions

      Latest(deps.head.versionConstraint.asString) match {
        case Some(kind) =>
          versions().candidates(kind)
        case None =>
          if (deps.head.versionConstraint.preferred.isEmpty)
            versions().candidatesInInterval(deps.head.versionConstraint.interval)
          else {
            val hasFullCrossVersionDeps = dependencies.exists {
              case s: JavaOrScalaDependency.ScalaDependency => s.fullCrossVersion
              case _                                        => false
            }

            val resolutionParams = ResolutionParams()
              .copy(scalaVersionOpt0 = scalaVersionOpt.filter(_ => hasFullCrossVersionDeps))

            val res = coursier.Resolve()
              .copy(
                dependencies = deps.take(1).map(_.copy(transitive = false)),
                repositories = repositories,
                resolutionParams = resolutionParams,
                cache = cache
              )
              .run()

            res.retainedVersions.get(deps.head.module)
              .flatMap { v =>
                res.projectCache0.get((deps.head.module, VersionConstraint.fromVersion(v)))
              }
              .map(_._2.version0)
              .iterator
          }
      }
    }
  }

  // Adds the final version of the first dependency in the java properties
  // (kind of ad hoc, that's mostly to launch mill…)
  private def extraProperties(res: Resolution): Seq[(String, String)] = {

    val mainVersionOpt = res
      .rootDependencies
      .headOption
      .map { dep =>
        res
          .projectCache0
          .get(dep.moduleVersionConstraint)
          .map(_._2.actualVersion0.asString)
          .getOrElse(dep.versionConstraint.asString)
      }

    val opt = for {
      dep <- dependencies.headOption
      v   <- mainVersionOpt
    } yield {
      val name = dep.module match {
        case j: JavaOrScalaModule.JavaModule  => j.module.name.value
        case s: JavaOrScalaModule.ScalaModule => s.baseModule.name.value
      }
      s"$name.version" -> v
    }

    opt
      .filter {
        case (k, _) =>
          // don't override a previously existing property
          !javaProperties.exists(_._1 == k)
      }
      .toSeq
  }

}

object AppDescriptor {

  @data(
    deprecatedSetters = true,
    deprecatedSettersMessage = "Use copy instead",
    deprecatedSettersSince = "2.1.25"
  ) case class GraalvmOptions(
    version: Option[String] = None,
    options: Seq[String] = Nil
  )

  /** Errors of the repositories, when none of them could list the versions of something
    *
    * @param versionsOf
    *   what we tried to list the versions of, like "Scala" or "Scala Native"
    */
  private final case class ListingErrors(versionsOf: String, errors: Seq[String])

  /** Tries to find a scala version that all passed dependencies are available for.
    */
  private def dependenciesMaxScalaVersion(
    cache: Cache[Task],
    repositories: Seq[Repository],
    dependencies: Seq[JavaOrScalaDependency],
    constraintOpt: Option[VersionConstraint],
    verbosity: Int
  ): Either[ListingErrors, Option[String]] =
    modulesScalaVersions(cache, repositories, dependencies.map(_.module), verbosity).map {
      okScalaVersions =>
        dependenciesMaxScalaVersion0(
          cache,
          repositories,
          dependencies,
          constraintOpt,
          verbosity,
          okScalaVersions
        )
    }

  private def dependenciesMaxScalaVersion0(
    cache: Cache[Task],
    repositories: Seq[Repository],
    dependencies: Seq[JavaOrScalaDependency],
    constraintOpt: Option[VersionConstraint],
    verbosity: Int,
    okScalaVersions: Set[String]
  ): Option[String] = {

    def scalaVersionIsOk(dep: JavaOrScalaDependency.ScalaDependency, sv: String): Boolean = {

      val dep0 = dep.dependency(sv)
      // Errors are expected here, as dep0 doesn't exist for most Scala versions we try
      val depVersions = listVersions(cache, repositories, dep0.module).getOrElse(Set.empty)

      if (verbosity >= 2)
        System.err.println(
          s"Versions for ${dep0.module}: ${depVersions.toVector.sorted.mkString(", ")}"
        )

      dep.versionConstraint.latest.nonEmpty || {
        val preferredSet = dep.versionConstraint.preferred.toSet
        if (preferredSet.isEmpty)
          depVersions.exists { v =>
            dep.versionConstraint.interval.contains(Version(v))
          }
        else
          depVersions.exists { v =>
            preferredSet(Version(v))
          }
      }
    }

    val (stableVersions, unstableVersions) = okScalaVersions
      .toVector
      .map(Version(_))
      .sorted
      .partition(_.repr.forall(c => c.isDigit || c == '.'))

    val it = (stableVersions.reverseIterator ++ unstableVersions.reverseIterator).filter { sv =>
      dependencies.forall {
        case _: JavaOrScalaDependency.JavaDependency  => true
        case s: JavaOrScalaDependency.ScalaDependency => scalaVersionIsOk(s, sv.repr)
      }
    }

    val it0 = it.filter(satisfiesConstraint(_, constraintOpt, verbosity))

    if (it0.hasNext)
      Some(it0.next().repr)
    else
      None
  }

  private def dependenciesMaxScalaVersionAndPlatform(
    cache: Cache[Task],
    repositories: Seq[Repository],
    dependencies: Seq[JavaOrScalaDependency],
    constraintOpt: Option[VersionConstraint],
    verbosity: Int,
    platform: ScalaPlatform
  ): Either[ListingErrors, Option[(String, String)]] =
    platform
      .listAvailableVersions(cache, repositories)
      .left.map(ListingErrors(platform.description, _))
      .flatMap { platformVersions =>
        val it = platformVersions
          .toVector
          .map(Version(_))
          .sorted
          .reverseIterator
          .map { pfVer =>
            val pfSuffix = platform.suffix(pfVer.repr)
            val deps0    = dependencies.map(_.withPlatform(pfSuffix))
            dependenciesMaxScalaVersion(cache, repositories, deps0, constraintOpt, verbosity)
              .map(_.map((_, pfVer.repr)))
          }
        // stop at the first error, or at the first platform version that works
        it.find(res => res.isLeft || res.exists(_.nonEmpty))
          .getOrElse(Right(None))
      }

  private def modulesScalaVersions(
    cache: Cache[Task],
    repositories: Seq[Repository],
    modules: Seq[JavaOrScalaModule],
    verbosity: Int
  ): Either[ListingErrors, Set[String]] = {

    val scalaModules = modules.collect {
      case m: JavaOrScalaModule.ScalaModule => m
    }

    val scala2Versions = listVersions(cache, repositories, mod"org.scala-lang:scala-library")
    val scala3Versions = listVersions(cache, repositories, mod"org.scala-lang:scala3-library_3")
      .map(_.filterNot(_.endsWith("NIGHTLY"))) // Nightlies cannot be used as a "binary" version

    // Only bail out if we know no Scala version at all: some repositories (or mirrors of them)
    // may legitimately lack the Scala 2 or Scala 3 library
    val availableScalaVersions0 = (scala2Versions, scala3Versions) match {
      case (Left(scala2Errors), Left(scala3Errors)) =>
        Left(ListingErrors("Scala", scala2Errors ++ scala3Errors))
      case _ =>
        Right(scala2Versions.getOrElse(Set.empty) ++ scala3Versions.getOrElse(Set.empty))
    }

    availableScalaVersions0.map { availableScalaVersions =>
      // Only list them all from -v -v -v on: there are hundreds of them
      if (verbosity >= 2)
        System.err.println(
          s"Found ${availableScalaVersions.size} scala versions" + (if (verbosity >= 3) ":" else "")
        )
      if (verbosity >= 3)
        for (v <- availableScalaVersions.toVector.map(Version(_)).sorted)
          System.err.println(s"  ${v.repr}")

      // FIXME Throw if scalaModules.nonEmpty && availableScalaVersions.isEmpty?

      val sets = scalaModules.map { m =>
        val base = m.baseModule.orgName + "_"
        if (verbosity >= 2)
          System.err.println(
            s"Completing '$base' (org: ${m.baseModule.organization.value}, name: ${m.baseModule.name.value})"
          )
        val (n, compl) = coursier.complete.Complete(cache)
          .copy(repositories = repositories, input = base)
          .complete()
          .unsafeRun(wrapExceptions = true)(cache.ec)
        if (verbosity >= 2) {
          System.err.println(s"Found ${compl.length} completions:")
          for (c <- compl)
            System.err.println("  " + c)
        }
        val completed = compl
          .map(s => base.take(n) + s)
          .filter(_.startsWith(base)) // just in case
          .map(_.stripPrefix(base))
          .toSet
        val filter: String => Boolean =
          if (m.fullCrossVersion)
            completed
          else
            v => completed(JavaOrScalaModule.scalaBinaryVersion(v))
        if (verbosity >= 2) {
          System.err.println(s"Module $m supports ${completed.size} scala versions:")
          for (v <- completed.toVector.map(Version(_)).sorted) {
            val msg =
              if (filter(v.repr)) " (found)"
              else " (not found)"
            System.err.println(s"  ${v.repr}$msg")
          }
        }
        val filtered = availableScalaVersions.filter(filter)
        // If the filter yields no results (e.g. because the Complete API could not list
        // module names for this organisation, or because availableScalaVersions does not
        // yet include versions for the detected binary version), fall back to trying *all*
        // known Scala versions.  scalaVersionIsOk will then do the right thing by
        // checking the actual artifact existence in the repositories.
        if (filtered.isEmpty) availableScalaVersions else filtered
      }

      sets.foldLeft(availableScalaVersions)(_ intersect _)
    }
  }

  private def satisfiesConstraint(
    sv: Version,
    constraintOpt: Option[VersionConstraint],
    verbosity: Int
  ): Boolean =
    constraintOpt match {
      case None =>
        true
      case Some(c) =>
        // here, either c.interval isn't VersionInterval.zero, or c.preferred is non empty, anyway
        val inInterval           = c.interval.contains(sv)
        val lowerPreferredExists = c.preferred.forall(_.compareSemantic(sv) >= 0)

        lowerPreferredExists && inInterval
    }

  /** Lists the versions of `mod` in `repositories`
    *
    * @return
    *   the versions found in all the repositories, or the error of each repository if none of them
    *   could list versions
    */
  private[install] def listVersions(
    cache: Cache[Task],
    repositories: Seq[Repository],
    mod: Module
  ): Either[Seq[String], Set[String]] = {

    def forRepo(repo: Repository): Either[String, Set[String]] = {

      val logger = cache.loggerOpt.getOrElse(CacheLogger.nop)
      val t = for {
        _   <- Task.delay(logger.init())
        a   <- repo.versions(mod, cache.fetch).run.attempt
        _   <- Task.delay(logger.stop())
        res <- Task.fromEither(a)
      } yield res

      t.unsafeRun(wrapExceptions = true)(cache.ec)
        .map { case (v, _) => v.available0.map(_.repr).toSet }
    }

    val results = repositories.map(forRepo)
    val found   = results.collect { case Right(versions) => versions }
    if (found.isEmpty && results.nonEmpty)
      Left(results.collect { case Left(err) => err })
    else
      Right(found.foldLeft(Set.empty[String])(_ ++ _))
  }

  private val placeholder = VersionConstraint("_")
}
