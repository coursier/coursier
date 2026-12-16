package coursier.install

import dataclass.data

import cats.data.{NonEmptyList, Validated, ValidatedNel}
import cats.implicits._
import com.github.plokhotnyuk.jsoniter_scala.core._
import com.github.plokhotnyuk.jsoniter_scala.macros._
import coursier.internal.SharedRepositoryParser
import coursier.parse.RepositoryParser

/** Unprocessed source, meaning it's mostly made of strings rather than typed data.
  *
  * Repositories may have a releases-only: or snapshots-only: prefix. Its JSON form keeps them
  * apart, so that older versions, which don't accept these prefixes, can still read it.
  *
  * @param repositories
  * @param channel
  * @param id
  */
@data(
  deprecatedSetters = true,
  deprecatedSettersMessage = "Use copy instead",
  deprecatedSettersSince = "2.1.25"
) case class RawSource(
  repositories: List[String],
  channel: String,
  id: String
) {
  def source: ValidatedNel[String, Source] = {

    import RawAppDescriptor.validationNelToCats

    val repositoriesV = validationNelToCats(RepositoryParser.repositories(repositories))

    val channelV = Validated.fromEither(
      Channel.parse(channel)
        .left.map(NonEmptyList.one)
    )

    (repositoriesV, channelV).mapN {
      (repositories, channel) =>
        Source(
          repositories,
          channel,
          id
        )
    }
  }
  def repr: String =
    Codecs.write(this)(RawSource.codec)
}

object RawSource {

  // repositoryPrefixes holds the releases-only: or snapshots-only: prefixes of repositories, or "",
  // in the same order. Older versions ignore it, and only get the rest in repositories, which they
  // can parse.
  private final case class RawSourceJson(
    repositories: List[String],
    channel: String,
    id: String,
    repositoryPrefixes: Option[List[String]] = None
  )

  private val jsonCodec: JsonValueCodec[RawSourceJson] =
    JsonCodecMaker.make(
      CodecMakerConfig
        .withRequireCollectionFields(true)
        .withTransientEmpty(false)
    )

  implicit val codec: JsonValueCodec[RawSource] =
    new JsonValueCodec[RawSource] {
      def decodeValue(in: JsonReader, default: RawSource): RawSource = {
        val json = jsonCodec.decodeValue(in, jsonCodec.nullValue)
        val repositories = json.repositoryPrefixes match {
          case None => json.repositories
          case Some(prefixes) =>
            if (prefixes.length != json.repositories.length)
              in.decodeError("Expected as many repositoryPrefixes as repositories")
            val allowedPrefixes = "" +: SharedRepositoryParser.releasesOrSnapshotsOnlyPrefixes
            if (prefixes.exists(!allowedPrefixes.contains(_)))
              in.decodeError("Unexpected repository prefix")
            prefixes.zip(json.repositories).map { case (prefix, repo) => prefix + repo }
        }
        RawSource(repositories, json.channel, json.id)
      }
      def encodeValue(x: RawSource, out: JsonWriter): Unit = {
        val (prefixes, repositories) =
          x.repositories.map(SharedRepositoryParser.splitReleasesOrSnapshotsOnlyPrefix).unzip
        val prefixesOpt = if (prefixes.exists(_.nonEmpty)) Some(prefixes) else None
        jsonCodec.encodeValue(RawSourceJson(repositories, x.channel, x.id, prefixesOpt), out)
      }
      def nullValue: RawSource =
        null
    }

  def parse(input: String): Either[String, RawSource] =
    Codecs.read(input)(codec)

}
