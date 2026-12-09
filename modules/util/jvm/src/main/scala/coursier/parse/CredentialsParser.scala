package coursier.parse

import coursier.credentials.DirectCredentials
import coursier.util.Traverse._
import coursier.util.ValidationNel

object CredentialsParser {

  // host, optionally with a scheme and a port, like https://repo.example.com:8443, then an optional
  // realm in parentheses, then optional options in brackets, like [https-only=false,transparent=true]
  private val pattern =
    """((?:[a-zA-Z][a-zA-Z0-9+.-]*://)?[a-zA-Z0-9.-]*(?::[0-9]+)?)(\(.*\))?(\[[^\]]*\])?[ ]+([^ :][^:]*):(.*)""".r.pattern

  /** Options accepted in brackets, the same as the property file ones (see `FileCredentials`) */
  private val options: Map[String, (DirectCredentials, Boolean) => DirectCredentials] = Map(
    "auto"             -> ((c, b) => c.copy(matchHost = b)),
    "https-only"       -> ((c, b) => c.copy(httpsOnly = b)),
    "pass-on-redirect" -> ((c, b) => c.copy(passOnRedirect = b)),
    "transparent"      -> ((c, b) => c.copy(transparent = b))
  )

  private def withOptions(
    cred: DirectCredentials,
    optionsStr: String
  ): Either[String, DirectCredentials] =
    optionsStr
      .split(",", -1)
      .iterator
      .map(_.trim)
      .filter(_.nonEmpty)
      .foldLeft[Either[String, DirectCredentials]](Right(cred)) {
        case (acc, opt) =>
          acc.flatMap { cred0 =>
            opt.split("=", 2) match {
              case Array(key, value) =>
                val boolOpt = value.trim match {
                  case "true"  => Some(true)
                  case "false" => Some(false)
                  case _       => None
                }
                (options.get(key.trim), boolOpt) match {
                  case (Some(f), Some(b)) => Right(f(cred0, b))
                  case (None, _) =>
                    Left(
                      s"Unknown credentials option '${key.trim}' " +
                        s"(expected one of ${options.keys.toVector.sorted.mkString(", ")})"
                    )
                  case (_, None) =>
                    Left(
                      s"Invalid value for credentials option '${key.trim}': expected true or false"
                    )
                }
              case _ =>
                Left(s"Malformed credentials option '$opt', expected key=value")
            }
          }
      }

  def parse(s: String): Either[String, DirectCredentials] = {
    val m = pattern.matcher(s)
    if (m.matches()) {
      val cred = DirectCredentials(m.group(1), m.group(4), m.group(5))
        .copy(realm = Option(m.group(2)).map(_.stripPrefix("(").stripSuffix(")")))
      Option(m.group(3)) match {
        case Some(opts) => withOptions(cred, opts.stripPrefix("[").stripSuffix("]"))
        case None       => Right(cred)
      }
    }
    else
      Left("Malformed credentials") // FIXME More precise error message?
  }

  def parseSeq(input: String): ValidationNel[String, Seq[DirectCredentials]] =
    input
      .linesIterator
      .map(_.dropWhile(_.isSpaceChar)) // not trimming chars on the right (password)
      .filter(_.nonEmpty)
      .toVector
      .validationNelTraverse { s =>
        val e = parse(s)
        ValidationNel.fromEither(e)
      }

}
