package coursier.tests

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import coursier.{Artifacts, Fetch, Repositories}
import coursier.core.{Classifier, Configuration, Dependency, Extension, Type, VariantSelector}
import coursier.maven.{MavenRepository, MavenRepositoryLike}
import coursier.ivy.IvyRepository
import coursier.params.MavenMirror
import coursier.util.StringInterpolators._
import coursier.util.{InMemoryRepository, Task}
import coursier.version.VersionConstraint
import utest._

import coursier.tests.AssertCompat.assert
import scala.async.Async.{async, await}
import scala.concurrent.{ExecutionContext, Future}

object FetchTests extends TestSuite {

  import TestHelpers.{cache, cacheWithHandmadeMetadata, handmadeMetadataBase, validateArtifacts}

  private val fetch = Fetch()
    .noMirrors
    .withCache(cache)
    .withRepositories(Seq(Repositories.central))

  def enableModules(fetch: Fetch[Task]): Fetch[Task] =
    fetch.withRepositories {
      fetch.repositories.map {
        case m: MavenRepositoryLike.WithModuleSupport =>
          m.withCheckModule(true)
        case other => other
      }
    }

  private implicit val ec: ExecutionContext = TestHelpers.ec

  val tests = Tests {

    test("classifierRepositories") {
      val dir = Files.createTempDirectory("coursier-classifiers")
      try {
        val path = "org/example/lib/1.0/lib-1.0"
        def write(repo: String, suffix: String, content: String = ""): Path = {
          val file = dir.resolve(repo).resolve(path + suffix)
          Files.createDirectories(file.getParent)
          Files.write(file, content.getBytes(StandardCharsets.UTF_8))
        }
        def repo(name: String): MavenRepository = MavenRepository(dir.resolve(name).toUri.toString)

        write(
          "a",
          ".pom",
          """<project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId>
            |<artifactId>lib</artifactId><version>1.0</version></project>""".stripMargin
        )
        val sources = write("b", "-sources.jar")
        val dep     = dep"org.example:lib:1.0"
        val local = Fetch().noMirrors
          .withRepositories(Seq(repo("a"), repo("empty"), repo("original")))
          .addMirrors(MavenMirror(repo("b").root, repo("original").root))
          .addDependencies(dep)
          .addClassifiers(Classifier.sources)

        // A missing main JAR can also be optional, but must not fall back.
        write("b", ".jar")
        assert(local.withMainArtifacts().run() == Seq(sources.toFile))

        val jar = write("a", ".jar")
        val res = local.withMainArtifacts().runResult()
        assert(res.files == Seq(jar.toFile, sources.toFile))
        val (d, pub, artifact, file) = res.fullDetailedArtifacts0.last
        assert(d.module == dep.module)
        assert(pub.exists(_.classifier == Classifier.sources))
        assert(artifact.url == sources.toUri.toString)
        assert(file.contains(sources.toFile))
        assert(res.fullExtraArtifacts.isEmpty)

        val docs    = local.withClassifiers(Set(Classifier.javadoc))
        val missing = docs.runResult()
        assert(missing.files.isEmpty)
        assert(missing.fullDetailedArtifacts0.map(_._4) == Seq(None))
        val javadoc = write("b", "-javadoc.jar")
        assert(docs.run() == Seq(javadoc.toFile))

        val preferred = write("a", "-sources.jar")
        assert(local.run() == Seq(preferred.toFile))
        write("a", "-sources.jar.sha1", "0000000000000000000000000000000000000000")
        assert(local.eitherResult().isLeft)
      }
      finally {
        val paths = Files.walk(dir)
        try paths.sorted(java.util.Comparator.reverseOrder[Path]).forEach(Files.deleteIfExists(_))
        finally paths.close()
      }
    }

    test("artifactTypes") {
      test("default") {
        async {

          val res = await {
            fetch
              .addDependencies(dep"io.get-coursier:coursier-cli_2.12:1.1.0-M8")
              .futureResult()
          }

          await(validateArtifacts(res.resolution, res.artifacts.map(_._1)))
        }
      }

      test("sources") {
        async {

          val classifiers = Set(Classifier.sources)
          val res = await {
            fetch
              .addDependencies(dep"io.get-coursier:coursier-cli_2.12:1.1.0-M8")
              .withClassifiers(classifiers)
              .futureResult()
          }

          await(validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            classifiers = classifiers
          ))
        }
      }

      test("mainAndSources") {
        async {

          val classifiers   = Set(Classifier.sources)
          val mainArtifacts = true
          val res = await {
            fetch
              .addDependencies(dep"io.get-coursier:coursier-cli_2.12:1.1.0-M8")
              .withClassifiers(classifiers)
              .withMainArtifacts(mainArtifacts)
              .futureResult()
          }

          await {
            validateArtifacts(
              res.resolution,
              res.artifacts.map(_._1),
              classifiers = classifiers,
              mainArtifacts = mainArtifacts
            )
          }
        }
      }

      test("javadoc") {
        async {

          val classifiers = Set(Classifier.javadoc)
          val res = await {
            fetch
              .addDependencies(dep"io.get-coursier:coursier-cli_2.12:1.1.0-M8")
              .withClassifiers(classifiers)
              .futureResult()
          }

          await(validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            classifiers = classifiers
          ))
        }
      }

      test("mainAndJavadoc") {
        async {

          val classifiers   = Set(Classifier.javadoc)
          val mainArtifacts = true
          val res = await {
            fetch
              .addDependencies(dep"io.get-coursier:coursier-cli_2.12:1.1.0-M8")
              .withClassifiers(classifiers)
              .withMainArtifacts(mainArtifacts)
              .futureResult()
          }

          await {
            validateArtifacts(
              res.resolution,
              res.artifacts.map(_._1),
              classifiers = classifiers,
              mainArtifacts = mainArtifacts
            )
          }
        }
      }

      test("sourcesAndJavadoc") {
        async {

          val classifiers = Set(Classifier.javadoc, Classifier.sources)
          val res = await {
            fetch
              .addDependencies(dep"io.get-coursier:coursier-cli_2.12:1.1.0-M8")
              .withClassifiers(classifiers)
              .futureResult()
          }

          await(validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            classifiers = classifiers
          ))
        }
      }

      test("exotic") {
        test("orbit") {
          async {
            // should be in the default artifact types
            //

            val res = await {
              fetch
                .addDependencies(dep"org.eclipse.jetty.orbit:javax.servlet:3.0.0.v201112011016")
                .futureResult()
            }

            val urls = res.artifacts.map(_._1.url)
            assert(urls.contains(
              "https://repo1.maven.org/maven2/org/eclipse/jetty/orbit/javax.servlet/3.0.0.v201112011016/javax.servlet-3.0.0.v201112011016.jar"
            ))

            await(validateArtifacts(res.resolution, res.artifacts.map(_._1)))
          }
        }

        test("klib") {
          async {
            // should be in the default artifact types

            val res = await {
              fetch
                .addDependencies(dep"org.jetbrains.kotlinx:kotlinx-html-js:0.11.0")
                .futureResult()
            }

            val urls = res.artifacts.map(_._1.url)
            assert(urls.contains(
              "https://repo1.maven.org/maven2/org/jetbrains/kotlinx/kotlinx-html-js/0.11.0/kotlinx-html-js-0.11.0.klib"
            ))
            assert(urls.contains(
              "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-dom-api-compat/1.9.22/kotlin-dom-api-compat-1.9.22.klib"
            ))

            await(validateArtifacts(res.resolution, res.artifacts.map(_._1)))
          }
        }
      }
    }

    test("testScope") {

      val m2Local   = handmadeMetadataBase + "http/abc.com"
      val ivy2Local = handmadeMetadataBase + "http/ivy.abc.com"

      val m2Repo   = MavenRepository(m2Local)
      val ivy2Repo = IvyRepository.parse(ivy2Local + "/[defaultPattern]").toOption.get

      test("m2Local") {
        async {
          val res = await {
            fetch
              .addRepositories(m2Repo)
              .addDependencies(
                dep"com.thoughtworks:top_2.12:0.1.0-SNAPSHOT"
                  .copy(variantSelector = VariantSelector.ConfigurationBased(Configuration.test))
              )
              .futureResult()
          }

          val urls = res.artifacts.map(_._1.url).toSet

          assert(urls.exists(_.endsWith("/common_2.12-0.1.0-SNAPSHOT.jar")))
          assert(urls.exists(_.endsWith("/top_2.12-0.1.0-SNAPSHOT.jar")))
          assert(urls.exists(_.endsWith("/top_2.12-0.1.0-SNAPSHOT-tests.jar")))
          assert(urls.contains(
            "https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-annotations/2.9.0/jackson-annotations-2.9.0.jar"
          ))

          // those ones aren't here, unlike in the Ivy case
          // see below for more details
          assert(!urls.exists(_.endsWith("/common_2.12-0.1.0-SNAPSHOT-tests.jar")))
          assert(!urls.contains("https://repo1.maven.org/maven2/junit/junit/4.12/junit-4.12.jar"))

          await(validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            extraKeyPart = "_m2Local"
          ))
        }
      }

      test("ivy2Local") {
        async {
          val res = await {
            fetch
              .addRepositories(ivy2Repo)
              .addDependencies(
                dep"com.thoughtworks:top_2.12:0.1.0-SNAPSHOT"
                  .copy(variantSelector = VariantSelector.ConfigurationBased(Configuration.test))
              )
              .futureResult()
          }

          val urls = res.artifacts.map(_._1.url).toSet

          assert(urls.exists(_.endsWith("/common_2.12.jar")))
          assert(urls.exists(_.endsWith("/top_2.12.jar")))
          assert(urls.exists(_.endsWith("/top_2.12-tests.jar")))
          assert(urls.contains(
            "https://repo1.maven.org/maven2/com/fasterxml/jackson/core/jackson-annotations/2.9.0/jackson-annotations-2.9.0.jar"
          ))

          // those ones are here, unlike in the Maven case
          // brought via a test->test dependency of module top on module common, that can't be represented in a POM
          assert(urls.exists(_.endsWith("/common_2.12-tests.jar")))
          // brought via a dependency on the test scope of common, via the same test->test dependency
          assert(urls.contains("https://repo1.maven.org/maven2/junit/junit/4.12/junit-4.12.jar"))

          await {
            validateArtifacts(
              res.resolution,
              res.artifacts.map(_._1),
              extraKeyPart = "_ivy2Local"
            )
          }
        }
      }
    }

    test("properties") {

      val fetch0 = fetch
        .addRepositories(
          mvn"http://repository.splicemachine.com/nexus/content/groups/public",
          mvn"http://repository.mapr.com/maven"
        )
        .addDependencies(
          dep"com.splicemachine:splice_spark:2.8.0.1915-SNAPSHOT"
        )
        .mapResolutionParams(
          _.addForceVersion0(
            mod"org.apache.hadoop:hadoop-common" -> VersionConstraint("2.7.3")
          )
        )

      val prop = "env" -> "mapr6.1.0"

      // would be nice to have tests with different results, whether the properties
      // are forced or not

      test - async {
        val fetch = fetch0.mapResolutionParams(_.addForcedProperties(prop))
        val res = await {
          fetch.futureResult()
        }

        await(validateArtifacts(res.resolution, res.artifacts.map(_._1), fetch.resolutionParams))
      }

      test - async {
        val fetch = fetch0.mapResolutionParams(_.addProperties(prop))
        val res = await {
          fetch.futureResult()
        }

        await(validateArtifacts(res.resolution, res.artifacts.map(_._1), fetch.resolutionParams))
      }
    }

    test("publications") {
      test("ivy") {
        async {
          val artifactTypes = Seq(Type("info"))

          val res = await {
            fetch
              .withCache(cacheWithHandmadeMetadata)
              .addRepositories(
                IvyRepository.parse("http://ivy.abc.com/[defaultPattern]").toOption.get
              )
              .addDependencies(dep"test:a_2.12:1.0.0")
              .addArtifactTypes(artifactTypes: _*)
              .futureResult()
          }

          assert(res.artifacts.nonEmpty)
          assert(res.detailedArtifacts0.count(_._2.exists(_.ext == Extension("csv"))) == 1)

          await {
            validateArtifacts(
              res.resolution,
              res.artifacts.map(_._1),
              artifactTypes = artifactTypes.toSet
            )
          }
        }
      }
    }

    test("subset") {
      async {

        val res = await {
          fetch
            .addDependencies(dep"sh.almond:scala-kernel_2.12.8:0.7.0")
            .addRepositories(Repositories.jitpack)
            .futureResult()
        }

        await(validateArtifacts(res.resolution, res.artifacts.map(_._1)))

        val subsetRes = res.resolution.subset0(Seq(dep"sh.almond:scala-kernel-api_2.12.8")) match {
          case Left(ex)    => throw new Exception(ex)
          case Right(res0) => res0
        }

        val subsetArtifacts = await {
          Artifacts()
            .withResolution(subsetRes)
            .future()
        }

        await(validateArtifacts(subsetRes, subsetArtifacts.map(_._1)))

        val subsetSourcesArtifacts = await {
          Artifacts()
            .withResolution(subsetRes)
            .copy(classifiers = Set(Classifier.sources))
            .future()
        }

        await {
          validateArtifacts(
            subsetRes,
            subsetSourcesArtifacts.map(_._1),
            classifiers = Set(Classifier.sources)
          )
        }
      }
    }

    test("jai_core") {
      test("ko") {
        val cache1 = cache match {
          case cache: coursier.cache.MockCache[Task] =>
            cache.copy(dummyArtifact = _ => false)
        }
        try {
          val res = fetch
            .withCache(cache1)
            .addDependencies(dep"javax.media:jai_core:1.1.3")
            .run()
          println(s"res=$res")
          assert(false)
        }
        catch { case _: coursier.error.FetchError.DownloadingArtifacts => () }
      }

      test("ok") {
        async {
          val res = await {
            val osgeo = MavenRepository("https://repo.osgeo.org/repository/release")
            fetch
              .withRepositories(Seq(osgeo) ++ fetch.repositories)
              .addDependencies(dep"javax.media:jai_core:1.1.3")
              .future()
          }
          assert(res(0) != null)
        }
      }
    }

    // POMs with no <packaging> (Maven defaults to jar) but no main JAR on Maven Central.
    // Without an explicit packaging publication, the JAR is emitted as optional: fetch still
    // remembers it in fullDetailedArtifacts0, but a missing optional JAR does not yield a file
    // and does not fail the fetch.
    // (Relocation-only POMs such as bouncycastle:bctsp-jdk14:138 and
    // org.bouncycastle:bcprov-ext-jdk18on:1.78.1 are intentionally excluded.)
    test("missingJarDefaultPackaging") {
      def assertOptionalMissingJar(dep: Dependency, expectedJarUrl: String): Unit = {
        val cache1 = cache match {
          case cache: coursier.cache.MockCache[Task] =>
            cache.copy(dummyArtifact = _ => false)
        }
        val res = fetch
          .withCache(cache1)
          .addDependencies(dep)
          .runResult()

        val matching = res.fullDetailedArtifacts0.collect {
          case (_, _, art, fileOpt) if art.url == expectedJarUrl =>
            (art, fileOpt)
        }
        assert(matching.nonEmpty)
        val (art, fileOpt) = matching.head
        assert(art.optional)
        assert(fileOpt.isEmpty)

        // Successful artifacts / files omit the missing optional JAR
        assert(!res.artifacts.exists(_._1.url == expectedJarUrl))
        val expectedJarName = expectedJarUrl.substring(expectedJarUrl.lastIndexOf('/') + 1)
        assert(!res.files.map(_.getName).contains(expectedJarName))
      }

      test("jmxtools") {
        assertOptionalMissingJar(
          dep"com.sun.jdmk:jmxtools:1.2.1",
          "https://repo1.maven.org/maven2/com/sun/jdmk/jmxtools/1.2.1/jmxtools-1.2.1.jar"
        )
      }
      test("jmxri") {
        assertOptionalMissingJar(
          dep"com.sun.jmx:jmxri:1.2.1",
          "https://repo1.maven.org/maven2/com/sun/jmx/jmxri/1.2.1/jmxri-1.2.1.jar"
        )
      }
      test("jms") {
        assertOptionalMissingJar(
          dep"javax.jms:jms:1.1",
          "https://repo1.maven.org/maven2/javax/jms/jms/1.1/jms-1.1.jar"
        )
      }
    }

    test("url on lower version") {
      async {
        val res = await {
          fetch
            .addDependencies(
              dep"org.apache.commons:commons-compress:1.4.1",
              dep"org.apache.commons:commons-compress:1.5"
            )
            .addRepositories(
              InMemoryRepository.forDependencies(
                dep"org.apache.commons:commons-compress:1.4.1" ->
                  "https://repo1.maven.org/maven2/junit/junit/4.12/junit-4.12.jar"
              )
            )
            .futureResult()
        }

        await {
          validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            extraKeyPart = "_customurl"
          )
        }
      }
    }

    test("url and force version") {
      async {
        val params = fetch.resolutionParams
          .addForceVersion0(mod"org.apache.commons:commons-compress" -> VersionConstraint("1.5"))
        val res = await {
          fetch
            .withResolutionParams(params)
            .addDependencies(
              dep"org.apache.commons:commons-compress:1.5"
            )
            .addRepositories(
              InMemoryRepository.forDependencies(
                dep"org.apache.commons:commons-compress:1.5" ->
                  "https://repo1.maven.org/maven2/junit/junit/4.12/junit-4.12.jar"
              )
            )
            .futureResult()
        }

        await {
          validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            params,
            extraKeyPart = "_customurl2"
          )
        }
      }
    }

    test("gradle modules") {
      test("kotlinx-html-js") {
        test("no-support") {
          async {

            val res = await {
              fetch
                .addDependencies(
                  dep"org.jetbrains.kotlinx:kotlinx-html-js:0.11.0,variant.org.gradle.usage=kotlin-runtime,variant.org.jetbrains.kotlin.platform.type=js,variant.org.jetbrains.kotlin.js.compiler=ir,variant.org.gradle.category=library"
                )
                .futureResult()
            }

            await(validateArtifacts(res.resolution, res.artifacts.map(_._1)))
          }
        }

        test("support") {
          async {

            val res = await {
              enableModules(fetch)
                .addDependencies(
                  dep"org.jetbrains.kotlinx:kotlinx-html-js:0.11.0,variant.org.gradle.usage=kotlin-runtime,variant.org.jetbrains.kotlin.platform.type=js,variant.org.jetbrains.kotlin.js.compiler=ir,variant.org.gradle.category=library"
                )
                .futureResult()
            }

            await(validateArtifacts(
              res.resolution,
              res.artifacts.map(_._1),
              extraKeyPart = "_gradlemod"
            ))
          }
        }
      }

      test("android") {

        def withVariant(dep: Dependency, map: Map[String, VariantSelector.VariantMatcher]) =
          dep.copy(variantSelector = VariantSelector.AttributesBased(map))

        def testVariants(map: Map[String, VariantSelector.VariantMatcher]): Future[Unit] = async {
          val params = fetch.resolutionParams
          val res = await {
            enableModules(fetch.addRepositories(Repositories.google))
              .withResolutionParams(params)
              .addDependencies(
                withVariant(dep"androidx.core:core-ktx:1.15.0", map),
                withVariant(dep"androidx.activity:activity-compose:1.9.3", map),
                withVariant(dep"androidx.compose.ui:ui:1.7.5", map),
                withVariant(dep"androidx.compose.material3:material3:1.3.1", map)
              )
              .futureResult()
          }

          await(validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            params = params,
            extraKeyPart = "_gradlemod"
          ))
        }

        test("compile") {
          testVariants(
            Map(
              "org.gradle.usage"    -> VariantSelector.VariantMatcher.Equals("java-api"),
              "org.gradle.category" -> VariantSelector.VariantMatcher.Equals("library"),
              "org.jetbrains.kotlin.platform.type" -> VariantSelector.VariantMatcher.Equals("jvm")
            )
          )
        }

        test("runtime") {
          testVariants(
            Map(
              "org.gradle.usage"    -> VariantSelector.VariantMatcher.Equals("java-runtime"),
              "org.gradle.category" -> VariantSelector.VariantMatcher.Equals("library"),
              "org.jetbrains.kotlin.platform.type" -> VariantSelector.VariantMatcher.Equals("jvm")
            )
          )
        }
      }

      test("fallback from config") {

        def testVariants(
          config: Option[Configuration] = None,
          defaultAttributes: Option[VariantSelector.AttributesBased]
        )(
          dependencies: Dependency*
        ): Future[Unit] = async {
          val params = fetch.resolutionParams.copy(
            defaultConfiguration = config.getOrElse(fetch.resolutionParams.defaultConfiguration),
            defaultVariantAttributes =
              defaultAttributes.orElse(fetch.resolutionParams.defaultVariantAttributes)
          )
          val res = await {
            enableModules(fetch.addRepositories(Repositories.google))
              .withResolutionParams(params)
              .addDependencies(dependencies: _*)
              .futureResult()
          }

          await(validateArtifacts(
            res.resolution,
            res.artifacts.map(_._1),
            params = params,
            extraKeyPart = "_gradlemod"
          ))
        }

        test("compile") {
          val attr = VariantSelector.AttributesBased().copy(
            matchers = Map(
              "org.jetbrains.kotlin.platform.type" -> VariantSelector.VariantMatcher.Equals("jvm")
            )
          )
          testVariants(Some(Configuration.compile), defaultAttributes = Some(attr))(
            dep"androidx.core:core-ktx:1.15.0:compile"
          )
        }
        test("runtime") {
          val attr = VariantSelector.AttributesBased().copy(
            matchers = Map(
              "org.jetbrains.kotlin.platform.type" -> VariantSelector.VariantMatcher.Equals("jvm")
            )
          )
          testVariants(defaultAttributes = Some(attr))(
            dep"androidx.core:core-ktx:1.15.0"
          )
        }
      }
      test("sources") {
        test("compile") {
          async {
            val params = fetch.resolutionParams
              .copy(defaultConfiguration = Configuration.compile)
              .addVariantAttributes(
                "org.gradle.jvm.environment" ->
                  VariantSelector.VariantMatcher.Equals("standard-jvm"),
                "org.jetbrains.kotlin.platform.type" ->
                  VariantSelector.VariantMatcher.Equals("jvm")
              )
            val classifiers = Set(Classifier.sources)
            val attr        = Seq(VariantSelector.AttributesBased.sources)
            val res = await {
              enableModules(fetch.addRepositories(Repositories.google))
                .addDependencies(dep"org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
                .withClassifiers(classifiers)
                .withArtifactAttributes(attr)
                .withResolutionParams(params)
                .futureResult()
            }

            await(validateArtifacts(
              res.resolution,
              res.artifacts.map(_._1),
              classifiers = classifiers,
              artifactAttributes = attr,
              params = params
            ))
          }
        }

        test("default") {
          async {
            val params = fetch.resolutionParams.addVariantAttributes(
              "org.jetbrains.kotlin.platform.type" ->
                VariantSelector.VariantMatcher.AnyOf(Seq(
                  VariantSelector.VariantMatcher.Equals("androidJvm"),
                  VariantSelector.VariantMatcher.Equals("jvm")
                ))
            )
            val classifiers = Set(Classifier.sources)
            val attr        = Seq(VariantSelector.AttributesBased.sources)
            val res = await {
              enableModules(fetch.addRepositories(Repositories.google))
                .addDependencies(dep"androidx.compose.material3:material3:1.3.1")
                .withClassifiers(classifiers)
                .withArtifactAttributes(attr)
                .withResolutionParams(params)
                .futureResult()
            }

            await(validateArtifacts(
              res.resolution,
              res.artifacts.map(_._1),
              classifiers = classifiers,
              artifactAttributes = attr,
              params = params
            ))
          }
        }
      }
    }
  }
}
