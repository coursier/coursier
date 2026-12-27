package coursier.install

private[install] object AppName {

  /** Why `name` can't be the name of an installed app, if it can't, see `InstallDir.appNameError`
    */
  def error(name: String): Option[String] =
    if (name.isEmpty) Some("empty name")
    else if (name.startsWith(".")) Some("names cannot start with '.'")
    else if (name.exists(c => c == '/' || c == '\\')) Some("names cannot contain path separators")
    else if (name.contains(':')) Some("names cannot contain ':'")
    else if (name.exists(_.isControl)) Some("names cannot contain control characters")
    else None
}
