package coursier.maven

import coursier.core._
import coursier.maven.internal.MavenRepositoryHelpers
import coursier.util.{Artifact, EitherT, Monad}
import coursier.version.{Version => Version0}
import dataclass.{data, since}

object MavenRepository {

  def defaultConfigurations = MavenRepositoryInternal.defaultConfigurations

  private[coursier] def parseRawPomSax(str: String): Either[String, Project] =
    coursier.core.compatibility.xmlParseSax(str, new PomParser)
      .project

  private[coursier] def parseRawPomDom(str: String): Either[String, Project] =
    Pom.project(coursier.core.compatibility.xmlParseDom(str).toOption.get)

  private def actualRoot(root: String): String =
    root.stripSuffix("/")

  def apply(root: String): MavenRepository =
    new MavenRepository(actualRoot(root))
  def apply(root: String, authentication: Option[Authentication]): MavenRepository =
    new MavenRepository(
      actualRoot(root),
      authentication,
      changing = None,
      versionsCheckHasModule = true,
      checkModule = false
    )
  def apply(
    root: String,
    authentication: Option[Authentication],
    changing: Option[Boolean],
    versionsCheckHasModule: Boolean,
    checkModule: Boolean
  ): MavenRepository =
    new MavenRepository(root, authentication, changing, versionsCheckHasModule, checkModule)
}

@data(
  apply = false,
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class MavenRepository(
  root: String,
  authentication: Option[Authentication] = None,
  @since
  changing: Option[Boolean] = None,
  @since
  override val versionsCheckHasModule: Boolean = true,
  @since
  override val checkModule: Boolean = false,
  @since
  releases: Boolean = true,
  snapshots: Boolean = true
) extends MavenRepositoryLike.WithModuleSupport with Repository.VersionApi
    with MavenRepositoryHelpers {

  private[coursier] val internal = new MavenRepositoryInternal(
    root,
    authentication,
    changing,
    checkModule,
    releases,
    snapshots
  )

  def artifacts(
    dependency: Dependency,
    project: Project,
    overrideClassifiers: Option[Seq[Classifier]]
  ): Seq[(Publication, Artifact)] =
    internal.artifacts(dependency, project, overrideClassifiers)

  def moduleArtifacts(
    dependency: Dependency,
    project: Project,
    overrideAttributes: Option[VariantSelector.AttributesBased]
  ): Seq[(VariantPublication, Artifact)] =
    internal.moduleArtifacts(dependency, project, overrideAttributes)

  override def find0[F[_]](
    module: Module,
    version: Version0,
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, (ArtifactSource, Project)] =
    internal.find(module, version, fetch).map((this, _))

  def moduleDirectory(module: Module): String =
    internal.moduleDirectory(module)

  def urlFor(path: Seq[String], isDir: Boolean = false): String =
    internal.urlFor(path, isDir)

  def artifactFor(url: String, changing: Boolean): Artifact =
    internal.artifactFor(url, changing)

  def withChanging(changing: Boolean): MavenRepository =
    copy(changing = Some(changing))

  override def fetchVersions[F[_]](
    module: Module,
    fetch: Repository.Fetch[F]
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, (Versions, String)] =
    internal.fetchVersions(module, fetch)

  // skips the module existence check too, when this repository hosts no versions at all
  override def versions[F[_]](
    module: Module,
    fetch: Repository.Fetch[F],
    versionsCheckHasModule: Boolean
  )(implicit
    F: Monad[F]
  ): EitherT[F, String, (Versions, String)] =
    if (internal.hostsNothing) internal.noVersions
    else super.versions(module, fetch, versionsCheckHasModule)

  override def completeOpt[F[_]: Monad](fetch: Repository.Fetch[F]): Some[Repository.Complete[F]] =
    Some(MavenComplete(this, fetch, Monad[F]))
}
