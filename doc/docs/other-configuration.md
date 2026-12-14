---
title: Configuration
---

Coursier reads global configuration from four kinds of sources:

1. **Environment variables and Java system properties**
2. **The shared Scala CLI configuration file** (`config.json`, edited with `cs config`)
3. **Coursier's own configuration directory** (`credentials.properties`, `mirror.properties`, `channels/`)
4. **Maven's `settings.xml`** (mirrors and proxy settings only)

Most of these apply to both the `cs` CLI and the JVM library API — including tools built on it such
as Mill, Scala CLI, and sbt (through `lm-coursier`). Where the CLI, API, or bootstrap launchers
behave differently (notably for proxy setup and channels), the differences are noted below.

## Configuration files

| File | Default location | Path override | What coursier reads |
|---|---|---|---|
| **Scala CLI config file** | Linux / BSD: `~/.local/share/scalacli/secrets/config.json` (respects `XDG_DATA_HOME`)<br/>macOS: `~/Library/Application Support/ScalaCli/secrets/config.json`<br/>Windows: `%LOCALAPPDATA%\ScalaCli\data\secrets\config.json` | `SCALA_CLI_CONFIG`<br/>`scala-cli.config` | `repositories.default`, `repositories.mirrors`, `repositories.credentials`, `httpProxy.address`, `httpProxy.user`, `httpProxy.password` |
| **Coursier config directory** | Linux / BSD: `~/.config/coursier` (respects `XDG_CONFIG_HOME`)<br/>macOS: `~/Library/Application Support/Coursier` and `~/Library/Preferences/Coursier`<br/>Windows: `%APPDATA%\Coursier\config` | `COURSIER_CONFIG_DIR`<br/>`coursier.config-dir` | `credentials.properties`, `credentials/*.properties`, `mirror.properties`, `channels/*` (CLI only) |
| **Maven `settings.xml`** | `~/.m2/settings.xml` | `COURSIER_MAVEN_SETTINGS` / `coursier.maven-settings` (mirrors only)<br/>`CS_MAVEN_HOME` / `cs.maven.home`<br/>`MAVEN_HOME` / `maven.home` | `<mirrors>` (and any `<server>` matching a mirror's `<id>`), active `<proxies>` (when proxy setup runs) |

A few details about these files:

- **Scala CLI config file**: shared between coursier and [Scala CLI](https://scala-cli.virtuslab.org/),
  and managed with `cs config <key> [value…]` (or `scala-cli config`). Run `cs config --help` to
  list keys. Coursier only reads the six keys listed above; all other keys in `config.json` are
  only used by Scala CLI. Because the file can contain credentials, `cs config` requires its parent
  directory to be accessible only by its owner (`chmod 700`) on Linux and macOS.
- **Coursier config directory**: on macOS, both `~/Library/Application Support/Coursier` and
  `~/Library/Preferences/Coursier` are read, in that order. Setting `COURSIER_CONFIG_DIR` (or
  `coursier.config-dir`) replaces that list with a single directory.
- **Maven `settings.xml`**: coursier does **not** read `<repositories>`, `<profiles>`, or
  standalone `<servers>` unrelated to a mirror. Values are read literally: passwords encrypted with
  `settings-security.xml` are not decrypted, and property references like `${env.NEXUS_USER}` are
  not substituted.

## Environment variables and Java properties

Most settings exist as both an `UPPER_CASE` environment variable and a `dot.separated` Java system
property (for example `COURSIER_CACHE` and `coursier.cache`).

- **Environment variables win over Java properties** whenever both are set, with two exceptions:
  - For the remote cache server (`coursier.cache.server`, `coursier.cache.server.user`,
    `coursier.cache.server.password`), the **Java property** wins over the environment variable.
  - For Maven proxy lookup, `SetupProxy` checks both environment variables (`CS_MAVEN_HOME`,
    `MAVEN_HOME`) before either Java property (`cs.maven.home`, `maven.home`).
- **Passing Java properties to `cs`**: prefix them with `-J`, for example:

  ```text
  cs -J-Dcoursier.ttl="5 min" resolve org.typelevel:cats-core_3:2.12.0
  ```

- **Using coursier from sbt**: sbt shades coursier inside `lm-coursier`, so Java properties must be
  prefixed with `lmcoursier.internal.shaded.` (for example
  `-Dlmcoursier.internal.shaded.coursier.ttl="5 min"`). Environment variables are never shaded and
  work the same everywhere. Tools that embed `coursier-interface` (such as Mill and Scala CLI) keep
  coursier's `coursier.*` properties unshaded.

## Precedence by area

### Repositories

Default repositories are chosen by taking the **first** source that defines them (they replace each
other rather than merging):

1. `COURSIER_REPOSITORIES` environment variable (`|`-separated, or whitespace-separated if the value
   contains whitespace; ignored with a warning on stderr if it fails to parse)
2. `coursier.repositories` Java property (same format)
3. `repositories.default` in the Scala CLI `config.json` file
4. Built-in defaults: the local Ivy2 repository (`~/.ivy2/local`, whose base directory can be
   changed with the `coursier.ivy.home` Java property, then `ivy.home`) and Maven Central
   (`https://repo1.maven.org/maven2`). On Scala.js, Maven Central only.

On top of those defaults:

- **CLI**: `-r` / `--repository` **appends** repositories after the defaults. Pass `--no-default`
  (or prefix any `-r` value with `!`, like `-r '!central'`) to ignore all default repositories —
  including `COURSIER_REPOSITORIES` and `config.json` — and use only the `-r` ones.
- **API**: `Resolve#addRepositories` appends after `Resolve.defaultRepositories`;
  `Resolve#withRepositories` (or `.copy(repositories = …)`) replaces them.

See [Repositories](other-repositories.md) for repository syntax and how cache policies affect
resolution order across repositories.

### Repository mirrors

Mirrors from all configured sources are **combined** into one list and checked in order. The
**first matching mirror wins** for each repository:

1. **Primary `mirror.properties` file**:
   - `COURSIER_MIRRORS` environment variable (if set and non-empty), else
   - `coursier.mirrors` Java property (if set and non-empty), else
   - `mirror.properties` in each coursier config directory (`COURSIER_CONFIG_DIR` /
     `coursier.config-dir`, or the OS defaults)
2. **Extra `mirror.properties` file** (appended after step 1; does not replace it):
   - `COURSIER_EXTRA_MIRRORS` environment variable, else
   - `coursier.mirrors.extra` Java property
3. **`repositories.mirrors` in Scala CLI `config.json`**
4. **`<mirrors>` in Maven `settings.xml`**, located by:
   - `COURSIER_MAVEN_SETTINGS` environment variable, else `coursier.maven-settings` Java property:
     `false` / `off` / `0` disables reading Maven settings for mirrors; `true` / `on` / `1` keeps
     the directory lookup below; any other non-empty value is used directly as the path to
     `settings.xml`.
   - Otherwise, coursier checks `settings.xml` in `CS_MAVEN_HOME` (or `cs.maven.home`), then
     `MAVEN_HOME` (or `maven.home`), then `~/.m2`, and uses the **first directory that actually
     contains a `settings.xml` file** (so a `MAVEN_HOME` pointing at a Maven installation without a
     `settings.xml` at its root does not hide `~/.m2/settings.xml`).

A few things to keep in mind:

- **API**: `Resolve#addMirrors` **appends** mirrors *after* `Resolve.defaultMirrors`, so global
  mirrors still match first. Call `Resolve().noMirrors` first (or `.copy(mirrors = …)`) to replace
  global mirrors.
- **Bootstrap launchers** (`cs bootstrap`, non-standalone): read steps 1, 2, and 3 (reading
  `config.json` requires `cs` on `PATH`), but do **not** read Maven `settings.xml`.

See [Repository mirrors](other-mirrors.md) for mirror formats and Maven `mirrorOf` matching rules.

### Credentials

When a request requires authentication, the **first matching credential** for that host and realm
wins.

1. **Repository-embedded credentials** take precedence over all global credentials and are sent on
   the first request without waiting for an HTTP `401` challenge. This covers credentials in a
   repository URL (`-r https://user:pass@…`), `Authentication` passed on a `Repository` in the API,
   and `<server>` credentials attached to a `<mirror>` with the same `<id>` in Maven `settings.xml`.
2. **`repositories.credentials` in Scala CLI `config.json`** (checked before `COURSIER_CREDENTIALS`
   and `credentials.properties`).
3. **Either** `COURSIER_CREDENTIALS` / `coursier.credentials` **or** coursier's properties files —
   these two are **mutually exclusive**:
   - If `COURSIER_CREDENTIALS` (env) is set, it is read as a properties file when it starts with
     `/` or `file:`, and as inline `host user:password` lines otherwise.
   - Else if `coursier.credentials` (Java property) is set, the same rule applies.
   - Else (only when **neither** `COURSIER_CREDENTIALS` nor `coursier.credentials` is set),
     coursier reads `credentials.properties` in each coursier config directory, followed by every
     non-hidden `*.properties` file inside `credentials/` in each config directory.
4. **CLI `--credentials` and `--credential-file`** (and API `FileCache#addCredentials`):
   - **Appended after** steps 2 and 3, so a global credential for the same host matches before
     `--credentials` or `--credential-file` unless global credentials are cleared.
   - Pass `--use-env-credentials=false` on the CLI to drop **all** global credentials (steps 2 and
     3 — including `config.json` and `credentials.properties`, despite the flag's name) so that
     only `--credentials` and `--credential-file` are considered.
   - In the API, call `FileCache().noCredentials` before `.addCredentials(…)` (or
     `.copy(credentials = …)`) to replace global credentials.

Additional notes:

- **Maven `settings.xml` `<servers>`** are not read as general repository credentials; a `<server>`
  entry is only used when its `<id>` matches a `<mirror>` in the same `settings.xml`.
- **Bootstrap launchers** check `COURSIER_CREDENTIALS` / `credentials.properties` *before* Scala
  CLI `config.json` (the reverse of the CLI and API), and require `cs` on `PATH` to read
  `config.json`.

See [Credentials](other-credentials.md) for file formats, HTTPS-only rules, and debugging with
`COURSIER_HTTP_DEBUG=1`.

### HTTP and HTTPS proxy

Coursier does **not** read the `HTTP_PROXY`, `HTTPS_PROXY`, or `NO_PROXY` environment variables. It
relies on Java's standard proxy system properties (`http.proxyHost`, `https.proxyHost`,
`http.proxyPort`, `https.proxyPort`, `http.proxyUser`, `https.proxyUser`, `http.proxyPassword`,
`https.proxyPassword`, `http.nonProxyHosts`).

The `cs` CLI, bootstrap launchers, and `coursierapi.ProxySetup.setup()` automatically run
`Resolve.proxySetup()` at startup. The Scala library API does **not** run it automatically — it
uses whatever Java proxy properties are already set in the JVM unless your code calls
`Resolve.proxySetup()` or `SetupProxy.setup()`.

When `Resolve.proxySetup()` runs, sources interact in this order:

1. **Java system properties** already passed to the JVM (`-Dhttps.proxyHost=…`, etc.) are the
   starting point.
2. **Maven `settings.xml` `<proxies>`** are checked next. Unlike mirror lookup, proxy setup ignores
   `COURSIER_MAVEN_SETTINGS` and picks the **first set** directory among:
   1. `CS_MAVEN_HOME` (env)
   2. `MAVEN_HOME` (env)
   3. `cs.maven.home` (Java property)
   4. `maven.home` (Java property)
   5. `~/.m2`

   It looks for `settings.xml` only inside that chosen directory (so if `MAVEN_HOME` is set and has
   no `settings.xml` at its root, `~/.m2/settings.xml` is not tried). If the file exists, every
   active `<proxy>` entry sets the Java proxy properties above — **overwriting** any `-D` proxy
   properties already set (if several `<proxy>` entries are active, the last one wins).
3. **Authenticator check**: if an HTTP or HTTPS proxy now has both a host and a username (from
   `settings.xml` or `-D`), coursier registers a JVM-wide `java.net.Authenticator` (and enables
   `Basic` auth for HTTPS proxy tunnels unless `jdk.http.auth.tunneling.disabledSchemes` was
   explicitly set) and **stops**. Scala CLI `config.json` is not read.
4. **Scala CLI `config.json`** (`httpProxy.address`, `httpProxy.user`, `httpProxy.password`) is
   read **only if step 3 did not find an authenticated proxy** (meaning either no proxy was set, or
   the proxy from `-D` or `settings.xml` had no username). If `httpProxy.address` is set, it
   **overwrites** the Java proxy properties and registers the authenticator if a user is set.

Set `-Dcs.proxy-setup.debug=true` to print what `SetupProxy` reads and sets on stderr. See
[Proxy](other-proxy.md) for full details.

### Directories and cache locations

Unless noted otherwise, CLI options and API parameters take precedence over the environment
variable, which takes precedence over the Java property, which falls back to the OS default.

| Setting | Environment variable | Java property | Default | CLI / API override |
|---|---|---|---|---|
| [Main cache](cache.md) | `COURSIER_CACHE` | `coursier.cache` | Linux: `~/.cache/coursier/v1`<br/>macOS: `~/Library/Caches/Coursier/v1`<br/>Windows: `%LOCALAPPDATA%\Coursier\cache\v1` | `--cache`, `FileCache(location = …)` |
| [Archive cache](features-archive-cache.md) (also stores [JVMs](features-jvm.md)) | `COURSIER_ARCHIVE_CACHE` | `coursier.archive.cache` | Same parent as main cache, with `arc` instead of `v1` | `ArchiveCache(location = …)` |
| Coursier config directory | `COURSIER_CONFIG_DIR` | `coursier.config-dir` | See [Configuration files](#configuration-files) | — |
| Coursier data directory | `COURSIER_DATA_DIR` | `coursier.data-dir` | Linux: `~/.local/share/coursier`<br/>macOS: `~/Library/Application Support/Coursier`<br/>Windows: `%LOCALAPPDATA%\Coursier\data` | — |
| App install directory (`cs install`, `cs setup`) | `COURSIER_BIN_DIR`, then `COURSIER_INSTALL_DIR` | `coursier.install.dir` | `<data-dir>/bin` | `--install-dir` |
| Local Ivy2 repository (`ivy2Local`) | — | `coursier.ivy.home`, then `ivy.home` | `~/.ivy2/` | — |

### Cache behavior, downloads, retries, and debugging

CLI options and API parameters take precedence over environment variables and Java properties (note
the one exception for `coursier.cache.server*`, where the Java property wins over the environment
variable).

| Setting | Environment variable | Java property | Default | Notes |
|---|---|---|---|---|
| Cache policy / mode | `COURSIER_MODE` | `coursier.mode` | `update-changing,missing` | CLI: `-m` / `--mode` (e.g. `offline`, `force`) |
| Changing artifact [TTL](ttl.md) | `COURSIER_TTL` | `coursier.ttl` | `24 hours` | CLI: `-l` / `--ttl`; accepts `0s`, `Inf`, etc. |
| Checksums | `COURSIER_CHECKSUMS` | `coursier.checksums` | `SHA-1,none` | CLI: `--checksum`; comma-separated list |
| HTTP connect timeout | `COURSIER_CONNECT_TIMEOUT` | `coursier.connect-timeout` | `30 s` | `0` or `Inf` disables |
| HTTP read timeout | `COURSIER_READ_TIMEOUT` | `coursier.read-timeout` | `1 min` | `0` or `Inf` disables |
| Parallel downloads | — | `coursier.parallel-download-count` | `6` | Used by API and bootstrap launchers; CLI uses `-n` / `--parallel` (default `6`) |
| Max HTTP redirects | — | `coursier.http.maxRedirects`, then `http.maxRedirects` | `20` | — |
| `User-Agent` header | — | `coursier.http.agent` | `Coursier/2.1 (+https://github.com/coursier)` | CLI: `--user-agent`; `CI` adds `ci`, CLI adds `cli` |
| [Retries and rate limiting](other-retries.md) | `COURSIER_MAX_HTTP_RETRY_AFTER`, `COURSIER_MAX_THROTTLE_WAIT` | `coursier.exception-retry`, `coursier.max-http-retry-after`, `coursier.max-throttle-wait`, backoff & unreachable-host properties | See [Retries and rate limiting](other-retries.md) | `CI` raises rate-limit wait defaults; CLI: `--retry-count` |
| Archive extraction / integrity limits | `COURSIER_ARCHIVE_MAX_SIZE`, `COURSIER_ARCHIVE_MAX_ENTRIES` | `coursier.archive.max-size`, `coursier.archive.max-entries` | `8G`, `1000000` | `0` disables; size accepts `K`, `M`, `G`, `T` |
| Remote cache server | `COURSIER_CACHE_SERVER`, `COURSIER_CACHE_SERVER_USER`, `COURSIER_CACHE_SERVER_PASSWORD` | `coursier.cache.server`, `coursier.cache.server.user`, `coursier.cache.server.password` | (unset) | **Java property wins over env var** |
| HTTP & auth debugging | `COURSIER_HTTP_DEBUG` | `coursier.http.debug` | off | `true` / `1` / `enable` / `enabled` logs requests on stderr |
| Proxy setup debugging | — | `cs.proxy-setup.debug` | off | `true` logs `SetupProxy` actions on stderr |
| Terminal progress & color | `COURSIER_PROGRESS`, `COURSIER_NO_TERM`, `CI`, `INSIDE_EMACS` | — | auto-detected | `COURSIER_PROGRESS` (`true`/`1`/`enable` or `false`/`0`/`disable`) overrides `COURSIER_NO_TERM`; `CI` and `INSIDE_EMACS` disable ANSI output |
| Experimental CLI commands | `COURSIER_EXPERIMENTAL` | `coursier.experimental` | off | `1` or `true` enables hidden experimental commands |
| Windows JNI | `COURSIER_JNI` | `coursier.jni` | auto-detected | `force` or `false` (Windows only) |

### Application channels (CLI)

When resolving app descriptors (`cs install`, `cs launch`, `cs bootstrap`, `cs resolve`, `cs fetch`,
`cs search`, `cs setup`), channels are tried in this order:

1. Channels passed with `--channel`
2. Channels read from non-hidden files under `<config-dir>/channels/` (managed with `cs channel`).
   Pass `--file-channels=false` to ignore these files.
3. The built-in default channel (disable with `--default-channels=false` or a `!` prefix on
   `--channel`)
4. The contrib channel, only when `--contrib` is passed

## Disabling configuration files

### Maven `settings.xml`

- **To disable Maven mirrors**: set `COURSIER_MAVEN_SETTINGS=false` (also accepts `off` or `0`) or
  `-Dcoursier.maven-settings=false`. In the Scala API, `Resolve().noMirrors` ignores all mirror
  sources.
- **To disable Maven proxy settings** (for the CLI, bootstrap launchers, or `SetupProxy`):
  `COURSIER_MAVEN_SETTINGS=false` does **not** affect proxy setup. Point `CS_MAVEN_HOME` (or
  `-Dcs.maven.home=…`) at an empty or nonexistent directory instead:

  ```bash
  CS_MAVEN_HOME=/nonexistent cs …
  ```

- **To ignore Maven `settings.xml` completely** (both mirrors and proxies), set both:

  ```bash
  COURSIER_MAVEN_SETTINGS=false CS_MAVEN_HOME=/nonexistent cs …
  ```

### Scala CLI `config.json`

There is no dedicated boolean flag such as `SCALA_CLI_CONFIG=false`. To ignore the Scala CLI config
file, point `SCALA_CLI_CONFIG` (or `-Dscala-cli.config=…`) at a path that **does not exist** —
coursier treats a missing config file as empty:

```bash
SCALA_CLI_CONFIG=/nonexistent/config.json cs …
```

Do **not** point `SCALA_CLI_CONFIG` at `/dev/null`: because `/dev/null` exists and is empty rather
than valid JSON, opening it fails with a JSON parse error. (If you need an existing file, an empty
JSON object `{}` works.)

You can also bypass individual settings without disabling the whole file:

- Repositories: `--no-default` (CLI) or `Resolve().withRepositories(…)` (API)
- Credentials: `--use-env-credentials=false` (CLI) or `FileCache().noCredentials` (API)
- Mirrors: `Resolve().noMirrors` (API)

### Coursier's own config directory

To ignore `credentials.properties`, `credentials/*.properties`, `mirror.properties`, and
`channels/*`, point `COURSIER_CONFIG_DIR` (or `-Dcoursier.config-dir=…`) at an empty or nonexistent
directory:

```bash
COURSIER_CONFIG_DIR=/nonexistent cs …
```

Individual parts can also be bypassed:

- Credentials: `--use-env-credentials=false` (CLI) or `FileCache().noCredentials` (API)
- Mirrors: `Resolve().noMirrors` (API)
- Channels: `--file-channels=false` (CLI)

### Running isolated from all user config files

To run a command without picking up any user-level configuration files (useful in CI, scripts, or
when debugging):

```bash
COURSIER_CONFIG_DIR=/nonexistent \
SCALA_CLI_CONFIG=/nonexistent/config.json \
COURSIER_MAVEN_SETTINGS=false \
CS_MAVEN_HOME=/nonexistent \
cs …
```

Add `COURSIER_CACHE=$(mktemp -d)` if you also want a fresh cache, and pass `--no-default` /
`--use-env-credentials=false` if other `COURSIER_*` variables might already be set in the
environment.
