package coursier.maven

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReaderException, readFromString}
import coursier.core.{
  Authentication,
  Classifier,
  Configuration,
  Dependency,
  Extension,
  Module,
  Project,
  Publication,
  Repository,
  SnapshotVersioning,
  SnapshotVersions,
  Type,
  VariantPublication,
  Versions
}
import coursier.util.{Artifact, EitherT, Monad, WebPage}
import coursier.util.Monad.ops._
import coursier.version.Version

import scala.collection.compat._
import coursier.core.VariantSelector
import java.util.Locale

private[coursier] class MavenRepositoryInternal(
  root: String,
  authentication: Option[Authentication],
  changing: Option[Boolean],
  checkModule: Boolean,
  releases: Boolean,
  snapshots: Boolean
) {
  import Repository._
  import MavenRepositoryInternal._

  def moduleDirectory(module: Module): String =
    module.name.value

  // only used during benchmarks
  private[coursier] var useSaxParser = true

  private def modulePath(module: Module): Seq[String] =
    module.organization.value.split('.').toSeq :+ moduleDirectory(module)

  def moduleVersionPath(module: Module, version: Version): Seq[String] =
    modulePath(module) :+ toBaseVersion(version)

  // `MavenRepository.create` strips a trailing '/' from the root, but the case class `apply`
  // (and user-provided roots) may keep one; normalize here so URL building never yields a
  // double slash regardless of how the repository was constructed.
  private def rootUrl: String = root.stripSuffix("/")

  def urlFor(path: Seq[String], isDir: Boolean = false): String = {
    val b = new StringBuilder(rootUrl)
    b += '/'

    val it      = path.iterator
    var isFirst = true
    while (it.hasNext) {
      if (!isDir)
        if (isFirst)
          isFirst = false
        else
          b += '/'
      b ++= it.next()
      if (isDir)
        b += '/'
    }

    b.result()
  }

  def projectArtifact(path: Seq[String], version: Version): Artifact =
    Artifact(
      urlFor(path),
      Map.empty,
      Map.empty,
      changing = changing.getOrElse(isSnapshot(version)),
      optional = false,
      authentication = authentication
    )
      .withDefaultChecksums
      .withDefaultSignature

  private def versionsArtifact(module: Module): Artifact = {

    val path = modulePath(module) :+ "maven-metadata.xml"

    val artifact =
      Artifact(
        urlFor(path),
        Map.empty,
        Map("cache-errors" -> Artifact(
          "",
          Map.empty,
          Map.empty,
          changing = false,
          optional = false,
          None
        )),
        changing = true,
        optional = false,
        authentication = authentication
      )
        .withDefaultChecksums
        .withDefaultSignature

    artifact
  }

  private def actualSnapshotVersioningArtifact(
    module: Module,
    version: Version
  ): Artifact = {
    val path = moduleVersionPath(module, version) :+ "maven-metadata.xml"

    Artifact(
      urlFor(path),
      Map.empty,
      Map.empty,
      changing = true,
      optional = false,
      authentication = authentication
    )
      .withDefaultChecksums
      .withDefaultSignature
  }

  private def versionsFromListing[F[_]](
    module: Module,
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, (Versions, String)] = {

    val listingUrl = urlFor(modulePath(module)) + "/"

    // version listing -> changing (changes as new versions are released)
    val listingArtifact = artifactFor(listingUrl, changing = true)

    fetch(listingArtifact).flatMap { listing =>

      val files       = WebPage.listFiles(listingUrl, listing).toVector
      val rawVersions = WebPage.listDirectories(listingUrl, listing).toVector

      val res =
        if (files.contains("maven-metadata.xml"))
          Left("maven-metadata.xml found, not listing version from directory listing")
        else if (rawVersions.isEmpty)
          Left(s"No versions found at $listingUrl")
        else {
          val parsedVersions = rawVersions.map(Version(_))
          val nonPreVersions = parsedVersions.filter(_.items.forall {
            case t: Version.Tag => !t.isPreRelease
            case _              => true
          })

          val latest  = parsedVersions.max
          val release = if (nonPreVersions.nonEmpty) nonPreVersions.max else latest
          Right(Versions(
            latest,
            release,
            parsedVersions.toList,
            None
          ))
        }

      EitherT(F.point(res.map((_, listingUrl))))
    }
  }

  def tryListVersions(module: Module): Boolean = changing.forall(!_)

  /** Whether this repository hosts `version`, according to its `releases` and `snapshots` settings
    */
  private def hosts(version: Version): Boolean =
    if (isSnapshot(version)) snapshots else releases

  private def versionKind(version: Version): String =
    if (isSnapshot(version)) "snapshots" else "releases"

  def hostsNothing: Boolean = !releases && !snapshots

  def noVersions[F[_]](implicit F: Monad[F]): EitherT[F, String, (Versions, String)] =
    EitherT(F.point(Left(s"$rootUrl hosts neither releases nor snapshots")))

  /** `versions` without the versions this repository doesn't host, if any is left
    *
    * A latest hint for a version it doesn't host, or a release hint for one that isn't a hosted
    * release, is replaced by the latest hosted version of that kind, or left empty if there's none,
    * so that merged listings still see the latest version, and `latest.release` never gets a
    * snapshot.
    */
  private def hostedVersions(versions: Versions): Option[Versions] = {
    def hosted(version: Version): Option[Version] =
      Some(version).filter(v => v.repr.nonEmpty && hosts(v))
    val latest    = hosted(versions.latest0)
    val release   = hosted(versions.release0).filter(!isSnapshot(_))
    val available = versions.available0.filter(hosts)
    if (available.isEmpty && latest.isEmpty && release.isEmpty) None
    else {
      val releases = available.filter(!isSnapshot(_))
      val latestRelease =
        latest.filter(!isSnapshot(_)).orElse(if (releases.isEmpty) None else Some(releases.max))
      val release0 = release.orElse(latestRelease).getOrElse(Version(""))
      val latest0 = latest
        .orElse(Some(release0).filter(_.repr.nonEmpty))
        .orElse(if (available.isEmpty) None else Some(available.max))
        .getOrElse(Version(""))
      Some(versions.copy(latest0 = latest0, release0 = release0, available0 = available))
    }
  }

  def postProcessProject(project: Project): Either[String, Project] =
    Right {
      Pom.addOptionalDependenciesInConfig(
        project.copy(configurations = defaultConfigurations),
        Set(Configuration.empty, Configuration.default),
        Configuration.optional
      )
    }

  def fetchVersions[F[_]](
    module: Module,
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, (Versions, String)] = {

    def viaMetadata = EitherT[F, String, (Versions, String)] {
      val artifact = versionsArtifact(module)
      fetch(artifact).run.map { eitherStr =>
        for {
          str      <- eitherStr
          xml      <- coursier.core.compatibility.xmlParseDom(str)
          _        <- if (xml.label == "metadata") Right(()) else Left("Metadata not found")
          versions <- Pom.versions(xml)
        } yield (versions, artifact.url)
      }
    }

    def versions =
      if (tryListVersions(module))
        viaMetadata.orElse(versionsFromListing(module, fetch))
      else viaMetadata

    if (hostsNothing) noVersions
    else if (releases && snapshots) versions
    else
      versions.flatMap {
        case (versions0, url) =>
          val res = hostedVersions(versions0)
            .map((_, url))
            .toRight(s"No versions found at $url that $rootUrl hosts")
          EitherT(F.point(res))
      }
  }

  private def snapshotVersioning[F[_]](
    module: Module,
    version: Version,
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, SnapshotVersioning] = {
    val artifact = actualSnapshotVersioningArtifact(module, version)
    val task: F[Either[String, SnapshotVersioning]] = fetch(artifact).run.map { eitherStr =>
      for {
        str                <- eitherStr
        xml                <- coursier.core.compatibility.xmlParseDom(str)
        _                  <- if (xml.label == "metadata") Right(()) else Left("Metadata not found")
        snapshotVersioning <- Pom.snapshotVersioning(xml)
      } yield snapshotVersioning
    }
    EitherT(task)
  }

  def find[F[_]](
    module: Module,
    version: Version,
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, Project] =
    if (hosts(version))
      findProject(module, version, fetch)
    else
      EitherT(F.point[Either[
        String,
        Project
      ]](Left(s"$rootUrl doesn't host ${versionKind(version)}")))

  private def findProject[F[_]](
    module: Module,
    version: Version,
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, Project] =
    EitherT {
      def withSnapshotVersioning =
        snapshotVersioning(module, version, fetch).flatMap { snapshotVersioning =>
          val versioningOption =
            mavenVersioning(snapshotVersioning, Classifier.empty, Extension.jar)
              .orElse(mavenVersioning(snapshotVersioning, Classifier.empty, Extension.pom))
              .orElse(mavenVersioning(snapshotVersioning, Classifier.empty, Extension.empty))

          versioningOption match {
            case None =>
              EitherT[F, String, Project](
                F.point(Left("No snapshot versioning value found"))
              )
            case versioning @ Some(_) =>
              findVersioning(module, version, versioning, fetch)
                .map(_.copy(snapshotVersioning = Some(snapshotVersioning)))
          }
        }

      val res = findVersioning(module, version, None, fetch).run.flatMap { eitherProj =>
        if (eitherProj.isLeft && isSnapshot(version))
          withSnapshotVersioning.run.map(eitherProj0 =>
            if (eitherProj0.isLeft)
              eitherProj
            else
              eitherProj0
          )
        else
          F.point(eitherProj)
      }

      // keep exact version used to get metadata, in case the one inside the metadata is wrong
      res.map(_.map { proj =>
        if (proj.version0 == version) proj
        else proj.copy(actualVersionOpt0 = Some(version))
      })
    }

  def artifactFor(url: String, changing: Boolean): Artifact =
    Artifact(
      url,
      Map.empty,
      Map.empty,
      changing = changing,
      optional = false,
      authentication
    )

  /** Allows to adjust the module name that appears in the file name
    *
    * Doesn't change the one in the directory path
    *
    * Useful for some weird sbt plugin stuff
    */
  protected def fetchArtifactForModuleName[F[_]](
    module: Module,
    moduleNameInFileName: String,
    version: Version,
    versioningValue: Option[Version],
    fetch: Repository.Fetch[F]
  )(implicit F: Monad[F]): EitherT[F, String, Project] = {
    val directoryPath = moduleVersionPath(module, version)
    def pathFor(ext: String) =
      directoryPath :+ s"$moduleNameInFileName-${versioningValue.getOrElse(version).asString}.$ext"
    def baseModuleArtifact = projectArtifact(pathFor("module"), version)
    def basePomArtifact    = projectArtifact(pathFor("pom"), version)
    def pomArtifact =
      if (checkModule)
        basePomArtifact
          .copy(extra = Map("check" -> baseModuleArtifact))
      else
        basePomArtifact
    def pomProjectTask = fetch(pomArtifact).flatMap(parsePom(_, pomArtifact.url))
    if (checkModule) {
      val moduleProjectTask: EitherT[F, String, Either[String, Project]] =
        EitherT {
          val moduleArtifact = baseModuleArtifact
            // keep track of missing module files, so that we don't attempt to download
            // them over and over, and so that we know we can safely use a cached POM
            .copy(extra = Map("cache-errors" -> Artifact("")))
          fetch(moduleArtifact).run.flatMap {
            case Left(err) =>
              F.point(Right(Left(err)))
            case Right(content) =>
              parseModule(
                module,
                version.asString,
                content,
                moduleArtifact.url,
                directoryPath
              ).run.map(_.map(Right(_)))
          }
        }
      moduleProjectTask.flatMap {
        case Left(moduleFetchError) =>
          pomProjectTask.leftMap { pomError =>
            Seq(moduleFetchError, pomError).mkString(System.lineSeparator())
          }
        case Right(projectFromModule) => EitherT.point(projectFromModule)
      }
    }
    else
      pomProjectTask
  }

  def fetchArtifact[F[_]](
    module: Module,
    version: Version,
    versioningValue: Option[Version],
    fetch: Repository.Fetch[F]
  )(implicit F: Monad[F]): EitherT[F, String, Project] =
    fetchArtifactForModuleName(module, module.name.value, version, versioningValue, fetch)(F)

  def parsePom[F[_]](str: String, source: String = "")(implicit
    F: Monad[F]
  ): EitherT[F, String, Project] =
    EitherT.fromEither {
      val maybeProj =
        if (useSaxParser)
          try MavenRepositoryInternal.parseRawPomSaxMemoized(str)
          catch {
            case e: Exception =>
              val extra = if (source.isEmpty) "" else s" (while parsing $source)"
              Left(e.toString + extra)
          }
        else
          for {
            xml  <- coursier.core.compatibility.xmlParseDom(str)
            _    <- if (xml.label == "project") Right(()) else Left("Project definition not found")
            proj <- Pom.project(xml)
          } yield proj

      for {
        proj      <- maybeProj
        finalProj <- postProcessProject(proj)
      } yield finalProj
    }

  private def parseModule[F[_]](
    module: Module,
    version: String,
    str: String,
    uri: String,
    directoryPath: Seq[String]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, Project] =
    EitherT.fromEither {
      val res =
        try Right(readFromString(str)(GradleModule.codec))
        catch {
          case ex: JsonReaderException =>
            Left(s"Error reading $uri: $ex")
        }

      val checkedRes = res.flatMap { gradleMod =>
        val invalidFileUrls = gradleMod.variants.iterator
          .flatMap(_.files.iterator)
          .flatMap(file => resolveModuleFileUrl(directoryPath, file.url).left.toOption.iterator)
        if (invalidFileUrls.hasNext) Left(s"Error reading $uri: ${invalidFileUrls.next()}")
        else Right(gradleMod)
      }

      checkedRes.map { gradleMod =>
        val project = gradleMod.project(
          Some(
            GradleModule.Component(
              group = module.organization.value,
              module = module.name.value,
              version = version
            )
          )
        )
        if (project.module == module) project
        else project.copy(module = module)
      }
    }

  private def findVersioning[F[_]](
    module: Module,
    version: Version,
    versioningValue: Option[Version],
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, Project] =
    fetchArtifact(module, version, versioningValue, fetch).map { proj =>
      if (proj.version0 == version) proj
      else proj.copy(actualVersionOpt0 = Some(version))
    }

  private def artifacts0(
    dependency: Dependency,
    project: Project,
    isTest: Boolean,
    overrideClassifiers: Option[Seq[Classifier]]
  ): Seq[(Publication, Artifact)] = {

    val packagingTpeMap = project
      .packagingOpt
      .map { packaging =>
        val tpe = MavenAttributes.typeDefaultClassifier(packaging)
        val ext = MavenAttributes.typeExtension(packaging)
        (tpe, ext) -> packaging
      }
      .toMap

    def artifactOf(publication: Publication) = {

      val versioning = project
        .snapshotVersioning
        .flatMap(versioning =>
          mavenVersioning(
            versioning,
            publication.classifier,
            MavenAttributes.typeExtension(publication.`type`)
          )
        )

      val path =
        moduleVersionPath(dependency.module, project.actualVersion0) :+
          project.module.name.value +
          "-" +
          versioning.getOrElse(project.actualVersion0).asString +
          Some(publication.classifier.value).filter(_.nonEmpty).map("-" + _).mkString +
          "." +
          publication.ext.value

      val changing0 = changing.getOrElse(isSnapshot(project.actualVersion0))

      Artifact(
        rootUrl + path.mkString("/", "/", ""),
        Map.empty,
        Map.empty,
        changing = changing0,
        optional = true,
        authentication = authentication
      )
        .withDefaultChecksums
        .withDefaultSignature
    }

    val metadataArtifact = artifactOf(
      Publication(
        dependency.module.name.value,
        Type.pom,
        Extension.pom,
        Classifier.empty
      )
    )

    def artifactWithExtra(publication: Publication) = {
      val artifact = artifactOf(publication)
      artifact.copy(
        extra = artifact.extra + ("metadata" -> metadataArtifact)
      )
    }

    lazy val defaultPublications = {

      val name =
        if (dependency.publication.name.isEmpty)
          dependency.module.name.value
        else
          // no unit tests for that branch for now
          dependency.publication.name

      val packagingPublicationOpt = project
        .packagingOpt
        .filter(_ => dependency.attributes.isEmpty)
        .map { packaging =>
          Publication(
            name,
            packaging,
            MavenAttributes.typeExtension(packaging),
            MavenAttributes.typeDefaultClassifier(packaging)
          )
        }

      val types =
        // this ignores publication.ext if publication.`type` is empty… should we?
        if (dependency.publication.`type`.isEmpty)
          if (isTest)
            Seq((Type.jar, Extension.empty), (Type.testJar, Extension.empty))
          else
            Seq((Type.jar, Extension.empty))
        else
          Seq((dependency.publication.`type`, dependency.publication.ext))

      val extraPubs = types.map {
        case (type0, ext0) =>
          val ext = if (ext0.isEmpty) MavenAttributes.typeExtension(type0) else ext0

          val classifier =
            if (dependency.attributes.classifier.isEmpty)
              MavenAttributes.typeDefaultClassifier(type0)
            else
              dependency.attributes.classifier

          val tpe =
            if (dependency.publication.`type`.isEmpty)
              packagingTpeMap.getOrElse(
                (classifier, ext),
                MavenAttributes.classifierExtensionDefaultTypeOpt(classifier, ext)
                  .getOrElse(ext.asType)
              )
            else
              type0

          val optional = dependency.publication.isEmpty

          Publication(
            name,
            tpe,
            ext,
            classifier
          ) -> optional
      }

      val allPubs = packagingPublicationOpt.map(_ -> false).toSeq ++ extraPubs
      val optional = allPubs
        .groupBy(_._1)
        .view
        .mapValues(_.map(_._2).forall(identity))
        .iterator
        .toMap
      allPubs.map(_._1).distinct.map { pub =>
        (pub, optional(pub))
      }
    }

    overrideClassifiers
      .fold(defaultPublications) { classifiers =>
        classifiers.flatMap { classifier =>
          if (classifier == dependency.attributes.classifier)
            defaultPublications
          else {
            val ext = Extension.jar
            val tpe = packagingTpeMap.getOrElse(
              (classifier, ext),
              MavenAttributes.classifierExtensionDefaultTypeOpt(classifier, ext)
                .getOrElse(ext.asType)
            )

            Seq(
              Publication(
                dependency.module.name.value,
                tpe,
                ext,
                classifier
              ) -> true
            )
          }
        }
      }
      .map {
        case (pub, opt) =>
          val a = artifactWithExtra(pub).copy(optional = opt)
          (pub, a)
      }
  }

  def artifacts(
    dependency: Dependency,
    project: Project,
    overrideClassifiers: Option[Seq[Classifier]]
  ): Seq[(Publication, Artifact)] =
    if (project.relocated)
      Nil
    else
      dependency.variantSelector match {
        case c: VariantSelector.ConfigurationBased =>
          artifacts0(
            dependency,
            project,
            c.configuration == Configuration.test,
            overrideClassifiers
          )
        case attr: VariantSelector.AttributesBased =>
          if (project.variants.isEmpty) {
            val isTest = attr.equivalentConfiguration.exists(_ == Configuration.test)
            artifacts0(dependency, project, isTest, overrideClassifiers)
          }
          else
            Nil
      }

  def moduleArtifacts(
    dependency: Dependency,
    project: Project,
    overrideAttributes: Option[VariantSelector.AttributesBased]
  ): Seq[(VariantPublication, Artifact)] =
    dependency.variantSelector match {
      case _: VariantSelector.ConfigurationBased => Nil
      case a: VariantSelector.AttributesBased =>
        val a0 = a + overrideAttributes.getOrElse(VariantSelector.AttributesBased.empty)
        if (project.variants.isEmpty) Nil
        else {
          val attrOpt = {
            val maybeAttr = project.variantFor(a0)
            if (overrideAttributes.isEmpty)
              Some(maybeAttr.toTry.get) // things shouldn't throw at this point
            else
              maybeAttr.toOption
          }
          val directoryPath = moduleVersionPath(dependency.module, project.actualVersion0)
          attrOpt.toSeq.flatMap(project.variantPublications.getOrElse(_, Nil)).map { pub =>
            // Module files with invalid URLs are rejected when parsed, so this only throws
            // for projects that didn't come from parseModule
            val path = resolveModuleFileUrl(directoryPath, pub.url) match {
              case Left(err)    => throw new IllegalArgumentException(err)
              case Right(path0) => path0
            }
            val art = Artifact(urlFor(path)).withDefaultChecksums.copy(optional = false)
            (pub, art)
          }
        }
    }
}

private[coursier] object MavenRepositoryInternal {
  val SnapshotTimestamp = SnapshotVersions.Timestamp

  // Parsing a POM is a pure function of its content, and the same content is routinely
  // parsed several times in a same JVM (parent POMs and BOMs in particular). Softly
  // referenced keys let the entries be dropped upon memory pressure.
  private val pomParseCache
    : java.util.concurrent.ConcurrentMap[String, Either[String, Project]] =
    coursier.util.Cache.createMemoCache()
  private def parseRawPomSax(str: String): Either[String, Project] =
    coursier.core.compatibility.xmlParseSax(str, new PomParser).project
  private[maven] def parseRawPomSaxMemoized(str: String): Either[String, Project] =
    coursier.util.Cache.memoizeMethod(pomParseCache)(str)(parseRawPomSax)

  /** Resolves the URL of a file listed in a Gradle module file
    *
    * Like Gradle, this URL is taken as relative to the directory of the module file. It must not
    * have a scheme or a host, start with '/', or point outside of the repository: Gradle module
    * files on public repositories could otherwise make us download files from arbitrary hosts, or
    * read local files.
    *
    * @param directoryPath
    *   path of the directory of the module file, relative to the repository root
    * @param url
    *   file URL, as found in the module file
    * @return
    *   path of the file, relative to the repository root, or an error message
    */
  def resolveModuleFileUrl(
    directoryPath: Seq[String],
    url: String
  ): Either[String, Seq[String]] = {
    def error(reason: String) = Left(s"Invalid file URL '$url' in Gradle module ($reason)")
    // servers and file-based repositories may decode those, so we treat them as if they were
    def decodedSeparatorsAndDots(segment: String) =
      segment
        .toLowerCase(Locale.ROOT)
        .replace("%2e", ".")
        .replace("%2f", "/")
        .replace("%5c", "\\")
    val segments = url.split("/", -1).toSeq
    if (url.isEmpty)
      error("empty URL")
    else if (url.startsWith("/"))
      error("absolute path")
    else if (segments.head.contains(":"))
      error("absolute URL")
    else if (url.exists(c => c == '\\' || c == '?' || c == '#'))
      error("unexpected character")
    else if (decodedSeparatorsAndDots(segments.last).forall(_ == '.'))
      error("not a file")
    else
      segments.foldLeft[Either[String, List[String]]](Right(directoryPath.reverse.toList)) {
        case (Left(err), _) => Left(err)
        case (Right(acc), segment) =>
          decodedSeparatorsAndDots(segment) match {
            case ""  => error("empty path segment")
            case "." => Right(acc)
            case ".." =>
              acc match {
                case _ :: tail => Right(tail)
                case Nil       => error("points outside of the repository")
              }
            case decoded if decoded.exists(c => c == '/' || c == '\\') =>
              error("encoded path separator")
            case _ => Right(segment :: acc)
          }
      }.map(_.reverse)
  }

  def isSnapshot(version: Version): Boolean =
    SnapshotVersions.isSnapshot(version)

  def toBaseVersion(version: Version): String =
    version.repr match {
      case SnapshotTimestamp(null) => "SNAPSHOT"
      case SnapshotTimestamp(base) => base + "SNAPSHOT"
      case _                       => version.repr
    }

  def ivyLikePath(
    org: String,
    dirName: String,
    name: String,
    version: String,
    subDir: String,
    baseSuffix: String,
    ext: String
  ) =
    Seq(
      org,
      dirName,
      version,
      subDir,
      s"$name$baseSuffix.$ext"
    )

  def guessSnapshotVersion(
    version: String,
    timestamp: String,
    buildNumber: Int
  ): Version =
    Version(s"${version.dropRight("SNAPSHOT".length)}$timestamp-$buildNumber")

  def mavenVersioning(
    snapshotVersioning: SnapshotVersioning,
    classifier: Classifier,
    extension: Extension
  ): Option[Version] = {

    def validatedSnapshotVersions = snapshotVersioning
      .snapshotVersions
      .iterator
      .filter { v =>
        (v.classifier == classifier || v.classifier == Classifier("*")) &&
        (v.extension == extension || v.extension == Extension("*"))
      }
      .map(_.value0)

    val guessedVersionOpt = snapshotVersioning.buildNumber
      .map { buildNumber =>
        guessSnapshotVersion(
          snapshotVersioning.version0.asString,
          snapshotVersioning.timestamp,
          buildNumber
        )
      }
      .filter { guessedVersion =>
        // Make sure it is in the list, otherwise fallback to previous computation (first snapshot version)
        validatedSnapshotVersions.contains(guessedVersion)
      }

    guessedVersionOpt.orElse {
      validatedSnapshotVersions.find(_.asString.nonEmpty)
    }
  }

  val defaultConfigurations = Map(
    Configuration.compile -> Seq.empty,
    Configuration.runtime -> Seq(Configuration.compile),
    Configuration.default -> Seq(Configuration.runtime),
    Configuration.test    -> Seq(Configuration.runtime)
  )
}
