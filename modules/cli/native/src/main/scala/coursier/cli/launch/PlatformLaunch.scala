package coursier.cli.launch

import java.io.File

import cats.data.{Validated, ValidatedNel}
import cats.implicits._

import scala.util.{Failure, Try}

/** What launching applications needs from the platform the CLI runs on
  *
  * There's no JVM in the current process here, so that applications always run in another one.
  */
object PlatformLaunch {

  private def pythonMessage = "--python is not supported by this launcher"

  def mustFork: Boolean = true

  def checkOptions(fork: Option[Boolean], python: Boolean): ValidatedNel[String, Unit] = {
    val forkCheck =
      if (fork.contains(false))
        Validated.invalidNel(
          "--fork=false is not supported by this launcher, that isn't running on a JVM"
        )
      else
        Validated.validNel(())
    val pythonCheck =
      if (python) Validated.invalidNel(pythonMessage)
      else Validated.validNel(())
    (forkCheck, pythonCheck).mapN((_, _) => ())
  }

  // checkOptions doesn't let this be called
  def pythonProperties(): Try[Seq[(String, String)]] =
    Failure(new UnsupportedOperationException(pythonMessage))

  // checkOptions and mustFork don't let this be called
  def launch(
    hierarchy: Seq[(Option[String], Array[File])],
    mainClass: String,
    args: Seq[String],
    properties: Seq[(String, String)]
  ): Either[LaunchException, () => Unit] =
    throw new UnsupportedOperationException("Launching applications from the current process")
}
