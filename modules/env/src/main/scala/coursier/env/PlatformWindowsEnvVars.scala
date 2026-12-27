package coursier.env

import coursier.jniutils.WindowsEnvironmentVariables

/** Reads and writes the environment variables of the current Windows user, via JNI */
private[env] object PlatformWindowsEnvVars {

  // FIXME Should be coursier.paths.Util.useJni(), but it's not available from here.
  def enabledByDefault: Boolean =
    !System.getProperty("coursier.jni", "").equalsIgnoreCase("false")

  def get(name: String): Option[String] =
    Option(WindowsEnvironmentVariables.get(name))
  def set(name: String, value: String): Unit =
    WindowsEnvironmentVariables.set(name, value)
  def delete(name: String): Unit =
    WindowsEnvironmentVariables.delete(name)
}
