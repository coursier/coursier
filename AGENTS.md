# AGENTS Guide for `coursier/coursier`

This guide is for autonomous coding agents working in this repository.
Prefer minimal, local, reversible changes and follow existing patterns.

## Project snapshot

- Build tool: Mill (`./mill`) with config in `build.mill`.
- Languages: Scala (JVM + Scala.js + Scala Native), some Java, docs tooling.
- Test framework: uTest (`utest.runner.Framework`).
- Active cross Scala versions: `2.13.18`, `3.3.9`. `2.12.21` only for the modules sbt-coursier depends on (util, core, cache, coursier) and the modules testing them, see `ScalaVersions` in `mill-build`. Scala.js and Scala Native modules are Scala 3 only and not cross-built (no bracket in their task paths): `scala3` (3.3.x) for the former, `scala3Native` (3.9.x) for the latter, `cli.native` included (the JVM CLI uses `scala3Cli`).
- Formatting: Scalafmt (`.scalafmt.conf`, max column 100).
- CI source of truth: `.github/workflows/ci.yml`.

## Initial setup

- Initialize submodules before deeper work:
  - `git submodule update --init --recursive`
- For Scala.js / website work, install JS deps first:
  - `npm install --ignore-scripts`
- CI uses JDK 21; matching that reduces surprises.

## Build commands

- Compile all modules:
  - `./mill __.compile`
- Compile Scala.js modules (CI pattern):
  - `./mill -j1 __.js.__.compile`
- Link the Scala Native CLI launcher (only has the commands listed in its `Coursier.scala`, needs
  clang, and the libraries listed below for the Scala Native tests):
  - `./mill cli.native.nativeLink`
- Publish all modules locally (heavy):
  - `./mill -i __.publishLocal`
- Build the website (pages under `doc/docs`, processed by mdoc, then Docusaurus):
  - `./mill -i doc.generate --npm-install --yarn-run-build`

## Lint and formatting

- Check formatting (matches CI):
  - `scalafmt --check`
- Apply formatting:
  - `scalafmt`
- Check Scalafix rules (matches CI):
  - `./mill -i __.fix --check`
- Apply Scalafix rewrites:
  - `./mill -i __.fix`
- Enabled rules live in `.scalafix.conf`; `return` and `isInstanceOf` are both banned.
  Repository-specific rules are in `modules/scalafix-rules` (a Scala 2.13 module, as Scalafix
  loads rules through a 2.13 class loader), and reach Scalafix through
  `CsScalaModule#scalafixToolClasspath`.
- Treat compiler warnings as actionable.

## Test commands

- There are no commands aggregating test tasks: the CI selects test modules with Mill type
  selectors on marker traits of `mill-build` (`JvmCiTests`, `CrossJvmCiTests`), so that Mill's
  selective execution can skip the unaffected ones on pull requests
  (`.github/scripts/selective-tests.sh`). A new JVM test module reaches the CI by extending
  `CrossJvmCiTests` (under a cross module, runs in the job of its Scala version) or
  `JvmCiTests` (otherwise, runs in the Scala 2.13 jobs).
- Mill doesn't track the CI configuration and scripts: the script runs all tests when the Mill
  launchers, itself, or the paths in the job's `SELECTIVE_TESTS_EXTRA_PATHS` change, or when
  the parts of `ci.yml` that matter to the job do (its own definition, the jobs it transitively
  `needs`, the workflow-level settings). Changes to other jobs of `ci.yml`, like the release-only
  ones, don't disable selective execution. Comments and blank lines count (they can be part of a
  `run: |` script), and those preceding a job count as part of the job before it: put comments
  about a job inside it, and insert new jobs where no comment precedes the next one.
  `.github/scripts/selective-tests-test.sh` tests that logic (CI job `test-selective-tests-script`).
  Add any new script or file a selective job uses to that variable, or to the `extra-paths`
  input of the `selective-affected` action for the jobs using it (other `.github` changes don't
  disable selective execution).
- Run the JVM tests the CI runs for Scala 2.13:
  - `./mill -i '{__[2.13.18].__:CrossJvmCiTests,__:JvmCiTests}.testForked'`
- Run the JVM tests of the cross-built modules for another Scala version:
  - `./mill -i '__[2.12.21].__:CrossJvmCiTests.testForked'`
- Run all Scala.js tests:
  - `./mill -i -j1 '__:CsScalaJsTests.testForked'`
- Run all Scala Native tests:
  - `./mill -i '__:CsScalaNativeTests.testForked'`
  - (needs clang, plus libcurl and OpenSSL headers on Linux — `libcurl4-openssl-dev libssl-dev` —
    and `HttpsSmokeTests` requires network access to Maven Central; not to be confused with
    `nativeTests`, which runs the GraalVM native-image CLI tests)
  - XML is parsed with libxml2: `libxml2-dev` on Linux, shipped with macOS, and MSYS2's
    `mingw-w64-ucrt-x86_64-{libxml2,libiconv}` in `COURSIER_MINGW_PREFIX` for Windows
  - Archives are read with libarchive: `libarchive-dev` on Linux, `brew install libarchive` and
    `LIBRARY_PATH="$(brew --prefix libarchive)/lib"` on macOS, and MSYS2's
    `mingw-w64-ucrt-x86_64-libarchive` with its dependencies in `COURSIER_MINGW_PREFIX` for Windows
  - HTTP goes through libcurl on Linux and macOS and WinHTTP on Windows, digests through OpenSSL's
    libcrypto, CommonCrypto and BCrypt respectively (all picked at link time, `LinktimeInfo`)
- Run the launcher tests against the Scala Native CLI launcher (suites have to be enabled in
  `scala-native-tests` in `build.mill`, as the commands they use land there):
  - `./mill -i cli-tests.scala-native-tests.testForked`
- Link and run the Scala Native modules for Windows from Linux (the CI runs them on Windows):
  - `COURSIER_MINGW_TOOLCHAIN=<llvm-mingw dir>` makes them target `x86_64-w64-windows-gnu` with an
    [llvm-mingw](https://github.com/mstorsjo/llvm-mingw) toolchain, `COURSIER_MINGW_PREFIX=<dir>`
    adds the `include`/`lib` of zlib (the `ucrt64` dir of MSYS2's `mingw-w64-ucrt-x86_64-zlib`)
  - `COURSIER_NATIVE_TEST_RUNNER=<wine wrapper>` runs the test binaries through Wine; Wine's
    WinHTTP differs from Windows' in places, the tests check `TestUtil.underWine` there. The
    `InstallTests` run needs a Windows JRE in `WINEPATH`, and its `sbt.bat` never ends in Wine's `cmd`
  - these are Mill task inputs: switching them relinks everything
- Run docker-focused tests:
  - `./mill -i 'docker[_].test.testForked'`
- Only run the tests affected by local changes (like the CI does for pull requests):
  - `export COURSIER_SELECTIVE_TESTING=true` (fixed version, see `CoursierPublishModule`)
  - `./mill selective.prepare '<selector>'` before the changes
  - `./mill selective.run '<selector>'` after them (`selective.resolve` only lists them)
- Run native-launcher tests:
  - `./mill -i nativeTests`
- Run the `cs.sh` launcher script tests:
  - `./mill -i csShTests`

## Running a single test (important)

Cross module names include brackets, so quote task paths in shells.

- Run one test module:
  - `./mill 'tests.jvm[2.13.16].test.testForked'`
- Run one test class via `testOnly`:
  - `./mill 'tests.jvm[2.13.16].test.testOnly' coursier.tests.VersionTests`
- Run one class in another module:
  - `./mill 'core.jvm[2.13.16].test.testOnly' coursier.core.MavenVersioningTests`
- List discovered tests if unsure about names:
  - `./mill 'tests.jvm[2.13.16].test.discoveredTestClasses'`

Notes:
- Most suites are `object ... extends TestSuite` with names ending in `Tests`.
- The Scala.js modules are Scala 3 only and are not cross-built, so their task paths carry no
  bracket: `*.js.test.*`, e.g. `./mill 'tests.js.test.testForked'`.

## High-value verification patterns

- Scala/JVM code changes:
  - `./mill __.compile`
  - `./mill -i '{__[2.13.18].__:CrossJvmCiTests,__:JvmCiTests}.testForked'`
- Scala.js code changes:
  - `npm install --ignore-scripts`
  - `./mill -i -j1 __.js.__.compile`
  - `./mill -i -j1 '__:CsScalaJsTests.testForked'`
- Scala Native code changes:
  - `./mill -i cache.native.compile`
  - `./mill -i '__:CsScalaNativeTests.testForked'`
  - `./mill -i cli.native.nativeLink` then run the binary it writes to `nativeLink.dest`
  - compiling is not a portability gate on either Scala.js or Scala Native: `java.*` references are
    typechecked against the JVM's bootclasspath and only fail in the linker. Always link or run.
- Docs changes:
  - `./mill -i doc.generate --npm-install --yarn-run-build`
- Public API / compatibility-sensitive changes:
  - `./mill -i -k __.mimaReportBinaryIssues`

## Code style guidelines

### Formatting

- Let Scalafmt drive layout; do not manually fight formatter output.
- Keep changes focused; avoid unrelated formatting churn.
- Keep lines and wrapping compatible with existing style.

### Imports

- Keep imports grouped with blank lines between groups:
  1) Java/Scala stdlib
  2) third-party dependencies
  3) internal `coursier.*` imports
- Prefer explicit imports in production code when practical.
- Wildcard imports are acceptable where already idiomatic (notably `utest._`).
- Remove unused imports whenever touching a file.

### Types and APIs

- Add explicit result types for public or widely reused methods.
- Use inference for obvious local vals/helpers.
- Prefer existing domain types over primitive strings when available.
- Consider binary compatibility for public APIs (MiMa is part of CI).

### Naming

- Package names: lowercase.
- Types/objects/traits: PascalCase.
- Methods/vals/vars: camelCase.
- Tests: descriptive names, usually ending in `Tests`.

### Error handling

- Fail explicitly with useful context rather than silently ignoring issues.
- Use `NonFatal` for broad exception catches in runtime code.
- In build logic, use task failures / `sys.error` for unrecoverable states.
- Avoid swallowing exceptions unless behavior is intentionally best-effort.

### Concurrency and resources

- Reuse existing execution-context patterns in each module.
- Ensure temp files/dirs are cleaned in tests.
- Prefer structured resource handling (`Using`, `try/finally`) where needed.
- Preserve platform guards (`Properties.isWin`, etc.) in cross-platform paths.

### Testing approach

- Add tests close to the changed module (`modules/*/(jvm|js|native|shared|jvm-native)/src/test`).
- `shared` is JVM + JS + Native, `jvm-native` is JVM + Native. Tests in `cache/jvm-native` run on
  both, against `RawHttpServer` rather than http4s.
- `modules/cli/jvm-native` is shared by the JVM CLI (on `scala3Cli`) and `cli.native` (on
  `scala3Native`).
- Prefer targeted unit tests before broad suites.
- Keep tests deterministic and CI-friendly.
- Reuse existing test infra helpers for network/repository scenarios.

## Build definition conventions

- Follow existing `Cross` + shared-source composition patterns.
- Keep Scala-version logic centralized (typically `mill-build/src/.../Deps.scala`).
- Avoid hardcoding duplicated version values across files.
- C sources of Scala Native modules go under `src/main/c` (see `CsScalaNativeModule#cSources`).
- Keep CI and local command docs aligned when adding top-level tasks.

## Agent workflow

1. Read nearby code and mirror local idioms.
2. Implement the smallest change that solves the task.
3. Run narrow tests first, then broader checks.
4. Report exact commands run and any skipped checks.

## Cursor / Copilot rules in this repo

- No `.cursor/rules/` directory found.
- No `.cursorrules` file found.
- No `.github/copilot-instructions.md` file found.
- If any appear later, treat them as authoritative and update this file.
