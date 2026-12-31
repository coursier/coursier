package coursier.cli.launch

import java.io.File
import java.lang.reflect.Modifier
import java.net.{URL, URLClassLoader}

import ai.kien.python.Python
import cats.data.{Validated, ValidatedNel}

import scala.annotation.tailrec
import scala.util.Try

/** What launching applications needs from the platform the CLI runs on */
object PlatformLaunch {

  /** Whether applications can only be launched in another process by default */
  def mustFork: Boolean =
    // Can't dynamically load random stuff from the native launcher
    sys.props
      .get("org.graalvm.nativeimage.imagecode")
      .contains("runtime")

  /** Checks that this launcher supports the passed options */
  def checkOptions(fork: Option[Boolean], python: Boolean): ValidatedNel[String, Unit] =
    Validated.validNel(())

  /** Java properties that ScalaPy needs */
  def pythonProperties(): Try[Seq[(String, String)]] =
    Python().scalapyProperties.map(_.toSeq)

  def baseLoader: ClassLoader = {

    @tailrec
    def rootLoader(cl: ClassLoader): ClassLoader =
      Option(cl.getParent) match {
        case Some(par) => rootLoader(par)
        case None      => cl
      }

    rootLoader(ClassLoader.getSystemClassLoader)
  }

  /** Launches an application from the current JVM */
  def launch(
    hierarchy: Seq[(Option[String], Array[File])],
    mainClass: String,
    args: Seq[String],
    properties: Seq[(String, String)]
  ): Either[LaunchException, () => Unit] = {

    val loader0 = loader(
      hierarchy.map {
        case (nameOpt, files) =>
          (nameOpt, files.map(_.toURI.toURL))
      }
    )

    for {
      cls <- {
        try Right(loader0.loadClass(mainClass))
        catch {
          case e: ClassNotFoundException =>
            Left(new LaunchException.MainClassNotFound(mainClass, e))
        }
      }
      method <- {
        try {
          val m = cls.getMethod("main", classOf[Array[String]])
          m.setAccessible(true)
          Right(m)
        }
        catch {
          case e: NoSuchMethodException =>
            Left(new LaunchException.MainMethodNotFound(cls, e))
        }
      }
      _ <- {
        val isStatic = Modifier.isStatic(method.getModifiers)
        if (isStatic)
          Right(())
        else
          Left(new LaunchException.NonStaticMainMethod(cls, method))
      }
    } yield {
      () =>
        val currentThread      = Thread.currentThread()
        val previousLoader     = currentThread.getContextClassLoader
        val previousProperties = properties.map(_._1).map(k => k -> Option(System.getProperty(k)))
        try {
          currentThread.setContextClassLoader(loader0)
          for ((k, v) <- properties)
            sys.props(k) = v
          method.invoke(null, args.toArray)
        }
        catch {
          case e: java.lang.reflect.InvocationTargetException =>
            throw Option(e.getCause).getOrElse(e)
        }
        finally {
          currentThread.setContextClassLoader(previousLoader)
          previousProperties.foreach {
            case (k, None)    => System.clearProperty(k)
            case (k, Some(v)) => System.setProperty(k, v)
          }
        }
    }
  }

  def loader(hierarchy: Seq[(Option[String], Array[URL])]): ClassLoader =
    hierarchy.foldLeft(baseLoader) {
      case (parent, (None, urls)) =>
        new URLClassLoader(urls, parent)
      case (parent, (Some(name), urls)) =>
        new SharedClassLoader(urls, parent, Array(name))
    }
}
