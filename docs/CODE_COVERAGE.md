# Unit Test Code Coverage

This project measures unit-test code coverage with **[JaCoCo](https://www.jacoco.org/jacoco/)**, the
standard coverage library for JVM (Java/Kotlin) projects, driven through Gradle. JaCoCo instruments the
compiled bytecode while the test task runs, then emits HTML (for humans) and XML (for tools such as
SonarQube).

## TL;DR

```bash
# Windows
gradlew.bat test jacocoTestReport

# macOS / Linux
./gradlew test jacocoTestReport
```

Then open the HTML report:

```
build/reports/jacoco/test/html/index.html
```

## What's already set up

Coverage is wired into the Gradle build — you don't need to install anything beyond a JDK.

- The `jacoco` plugin is applied in [`build.gradle.kts`](../build.gradle.kts), its `toolVersion`
  taken from `jacoco` in `gradle/libs.versions.toml` (0.8.16, needed to instrument/run on current
  JDKs — this project builds on JDK 21+ and has been verified on JDK 25).
- `test` is `finalizedBy(jacocoTestReport)`, so **every test run refreshes the coverage report**.
- `jacocoTestReport` produces both **XML** (`xml.required = true`, consumed by SonarQube) and **HTML**
  (`html.required = true`).
- `jacocoTestCoverageVerification` is **enforced**: `check` (and so `build` and CI) runs it, and it
  fails below the limits in [The coverage gate](#the-coverage-gate).
- SonarQube is pointed at the JaCoCo XML via `sonar.coverage.jacoco.xmlReportPaths`, and `sonar`
  depends on `jacocoTestReport`, so a scan never uploads stale or missing coverage.

Tests live under `src/test/kotlin/` mirroring the main package (`com.jitunicornfx.insightidr.mcp`),
run on the JUnit Platform (`useJUnitPlatform()`) with `kotlin.test` assertions.

## Prerequisites

- **JDK 21 or newer.** The build declares no toolchain: it uses whichever JDK runs Gradle, and
  compiles against the JDK 21 API (`-Xjdk-release=21`) whichever that is. Development uses JDK 25;
  the CI workflow runs the suite on JDK 21 and 25. Verify with `java -version`.
- The Gradle **wrapper** (`gradlew` / `gradlew.bat`) — no separate Gradle install required.

## Running coverage

| Goal | Command |
|------|---------|
| Run tests + generate the report | `./gradlew test jacocoTestReport` |
| Just run tests (report auto-refreshes) | `./gradlew test` |
| Generate the report (runs tests first) | `./gradlew jacocoTestReport` |
| Re-run from a clean state | `./gradlew clean test jacocoTestReport` |

> On Windows use `gradlew.bat`. If a previous run was cached, add `--rerun-tasks` to force execution.

### Where the reports land

| Format | Path | Use |
|--------|------|-----|
| HTML | `build/reports/jacoco/test/html/index.html` | Open in a browser; drill down package → class → line. |
| XML  | `build/reports/jacoco/test/jacocoTestReport.xml` | Machine-readable; consumed by SonarQube/CI. |
| JUnit results | `build/test-results/test/*.xml` | Per-test pass/fail details. |

### Reading the HTML report

Open `index.html`. JaCoCo reports several **counters**; the ones to watch:

- **Instructions / Lines** — how much code executed. This is the headline number.
- **Branches** — how many `if`/`when`/`?:` branches were taken (catches untested edge cases).
- **Methods / Classes** — breadth of what was touched at all.

Green = covered, yellow = partially covered branch, red = not executed. Click into a class to see
line-by-line highlighting.

## Current baseline

Measured 2026-12-28 with every task re-run and the Gradle build cache off (Gradle 9.9.4, Kotlin 2.5.0,
JaCoCo 0.8.16, JDK 25, Windows): **95.2% line / 94.7% method / 79.3% branch** (5,319 of 5,585 lines,
1,004 of 1,060 methods, 2,881 of 3,633 branches) across **740 tests**, none skipped.

**Branch coverage fell from 84.2% (0.4.6) without any test being lost.** JaCoCo 0.8.16 counts
branches in the bytecode Kotlin 2.5 generates for an exhaustive `when` that it cannot take; filtering
it is only in JaCoCo's unreleased 0.8.17. Measured by building the same, unchanged sources with Kotlin
2.4.21 and with 2.5.0: total branches rose from 2,583 to 3,265 and missed ones from 408 to 710, so
branch coverage went from 84.2% to 78.3% (and instructions from 93.1% to 91.2%), with line coverage
flat. The rise since then, to 79.3%, is the tests added with this release. Expect the figure to jump
back when a JaCoCo release filters that bytecode. Every tool-domain source file - all v1/v2 IDR domains, the SIEM Alerts API tools, all Log
Search domains, `Rapid7Client`, `Config`, `ToolSupport` and `LogSearchSupport` - sits at **93-100% line
coverage**. The files that decide what a response looks like when it reaches the model are at
**97-100%**: `ResultBudget`, `RepeatedKeys` and `ValueCeiling` for the body, `RateLimit` and
`QueryContinuation` for what is said about a 429 or a refused continuation. The full **146-tool**
inventory is verified by listing tools through an in-process MCP client, and `ToolSchemaBoundsTest`
reads every tool's schema the same way.

The files below the rest, and why:

`Main.kt` sits around **51%**. The Clikt command (option parsing, the `run()` dispatch, the
config-error path and the refuse-to-start rule) is tested through injected seams, and
`buildHttpRuntime` is driven **over a real socket** by `HttpRuntimeTest`: the request guard in front of
the routes, Streamable HTTP and both legacy SSE paths through the SDK's own clients, the idle expiry
and cap on Streamable HTTP sessions, the end of a legacy session when its client disconnects, and the
update notice including its grace period. What remains
untested is what cannot be run in a unit test: `runStdio`, `runServer` and the blocking
`engine.start(wait = true)`. The one shutdown hook they register is `ShutdownSequence` (90% line),
whose ordering - stop steps newest first, then a bounded wait for the transport's teardown, then the
staged-update swap last - `ShutdownSequenceTest` drives directly.

`UpdateInstaller.kt`, `SpoolStore.kt` and `UploadPolicy.kt` sit at **88.3-89.6%** (88.3%, 88.5% and
89.6%), and `HttpTransportSecurity.kt` at 100%; the gate holds each of the four at 87% at least. The uncovered
remainder is environment-bound rather than untested logic: the production `HttpClient(OkHttp)` branch
(tests always inject a `MockEngine`); the paths that only execute when the JVM is genuinely running
from a JAR (`runningJar()` resolving a real code source, the real `Staged` outcome); and the branches
for a platform or volume this machine is not - POSIX permissions, and a volume that keeps no ACLs.

**The suite is run on one Windows machine, and CI has yet to run.** `.github/workflows/ci.yml` runs
`check shadowJar` on Linux and Windows with JDK 21 and 25, but it has not run yet: whether the suite and
the gate's margins hold on Linux, and on an elevated Windows runner, is unverified. Tests *branch* on the
platform rather than being skipped on the other one, so the executed count is the same everywhere and
a skipped security test cannot hide; and wherever a decision depends on the platform
(`UpdateInstaller.isWindows`, `SpoolStore.Privacy.of`), the decision is a pure function that is tested
with the other platform's answer passed in. The exceptions are two cases only Windows has at all, and
which would pass vacuously elsewhere: an elevated token whose files belong to the Administrators group
(the answer `Privacy.of` is handed in place of a real elevated run), and an existing spool directory
whose ACL shuts out its own owner. Those two tests are marked Windows-only.

One more exception is by JVM, not by platform. The tests that measure how much a rendering allocates
(in `ResultBudgetTest`, `ResultBudgetDensityTest`, `ValueCeilingTest`, `LogSearchSupportTest` and
`LogSearchSpoolToolsTest`) need
per-thread allocation counting, and are reported as skipped on a JVM that does not have it. On the JDK
used here they run, and they rest on the 512 MB heap that `build.gradle.kts` gives the test worker.

### How the tests themselves are checked

Coverage says a line ran, not that a test would notice it breaking. The security-relevant changes in
this codebase were **mutation-tested** as they were written: the guard is deliberately broken (a
comparison negated, a check removed, an old bug put back) and the suite must fail. Roughly one change
in three had a mutant survive at first, and each survivor was a real gap: an assertion that held
regardless of the code, a check masked by a second layer, a platform branch that asserted nothing, a
test fixture that made the interesting path unreachable.

Branch coverage trails line coverage because each tool has many independent optional parameters;
exercising every combination isn't necessary.

### Update-check coverage

The GitHub update check is deliberately structured so its logic is testable away from the network and
the server lifecycle:

- **`UpdateChecker.kt` (98% line)** — `UpdateCheckerTest` covers version comparison (numeric ordering
  so `0.1.10` > `0.1.9`, `v` prefixes, short forms, SemVer pre-release precedence so `0.5.0` >
  `0.5.0-rc1`, `+build` metadata ignored, non-numeric garbage), a body with no length read only up to
  the 1 MB cap,
  release-payload parsing, and the network path via Ktor's `MockEngine` — including that failures
  (5xx, rate limiting, an offline transport) degrade to "no update" instead of throwing, and that
  **no `X-Api-Key` or `Authorization` header is ever sent to GitHub**. Security-specific cases pin the
  strict tag allow-list (a tag carrying newlines, prose, ANSI escapes or injected instructions is
  rejected outright, so it can never reach the LLM client) and asset validation (a missing or
  malformed `sha256:` digest, a non-GitHub or plaintext download host, a host using suffix or
  userinfo trickery, a path-like asset name, and implausible sizes are all refused).
- **Notification delivery** — `UpdateNotificationTest` connects a real in-process MCP client and
  asserts the client actually receives `notifications/message` with the expected logger name and
  payload, that an up-to-date server stays silent, and that the `logging` capability is negotiated.
- **Opt-out** — `INSIGHTIDR_DISABLE_UPDATE_CHECK` parsing is covered in `UpdateCheckerTest`.

### Automatic-installation coverage

`UpdateInstaller` installs executable code, so its tests are written as a **refusal suite**: most
assert that a bad download changes nothing. `UpdateInstallerTest` builds real (tiny) JAR files on a
temp directory and drives the installer with a `MockEngine`, asserting for each hostile case that the
outcome is `Failed` *and* that the target JAR's SHA-256 is byte-for-byte unchanged:

| Case | Expected |
|------|----------|
| Digest doesn't match the bytes served | refused, target untouched |
| Correct digest but not a server JAR (no entry point) | refused, target untouched |
| Response longer than the advertised size | aborted mid-stream |
| Response shorter than advertised (truncated) | refused |
| Asset URL on a non-GitHub host | refused, **zero requests sent** |
| Redirect to a non-GitHub host | refused after one request |
| Redirect loop | abandoned at the hop limit |
| Redirect missing `Location`, or an HTTP error | refused |
| Release with no verifiable asset | refused |
| Staged file altered after verification | refused, running JAR untouched |
| Another process holds the install lock | skipped, running JAR untouched |
| JAR reports another version than its tag, or none | refused, target untouched, nothing staged |
| Staged JAR does not report the staged version | not swapped in at exit, discarded |
| Target already byte-identical to the release | `Installed` with zero requests; `Failed` if it reports no version |

The success paths are covered too — a good download installs and cleans up its staging file, a GitHub
CDN redirect is followed and installed, `tryAtomicSwap` replaces the target, `overwriteInPlace`
swaps contents and removes its backup, and `installStagedAtShutdown` refuses a staged file that isn't
a valid server JAR, and `sweepStaleSidecars` reaps old orphaned `.new` files while leaving the JAR,
the install lock, fresh in-flight files, the `.bak` backup, and other JARs' sidecars untouched.

Three of these are regressions for defects an adversarial review found in the first cut of this code,
and each was confirmed to fail against the buggy version before the fix landed:

- **The backup captured the wrong file.** `staged.copyTo(backup)` put the *new* bytes in `.bak`
  (in Kotlin the receiver is the source), so the original was never preserved and the "rollback"
  re-applied the write that had just failed — while the cleanup deleted every remaining copy. The
  test now asserts the target is restored byte-for-byte *and* that `.bak` holds the original.
- **Verification was bound to the stream, not the file.** The digest was computed over the bytes in
  flight, but the *path* was installed — with the whole session as the gap on the staged path. Both
  swap paths now re-hash the file from disk against the digest that authorised it.
- **Nothing serialised installs across processes.** A JVM-scoped flag guarded a fixed `<jar>.new`
  path, while the normal stdio deployment runs one JVM per client. Staging is now a unique file and
  the sequence is held under a lock file beside the JAR.

The opt-out controls are covered in `ConfigTest` (truthy/falsey parsing of
`INSIGHTIDR_DISABLE_AUTO_UPDATE`, and that disabling installation leaves the notification running) and
in `MainTest` (`--no-auto-update`, `--no-update-check` implying it, and the rule that a command-line
flag can only ever *tighten* what the environment already disabled).

> **Gotcha worth knowing:** JUnit silently ignores test methods that don't return `void`. In Kotlin,
> `@Test fun foo() = runBlocking { ... }` whose last expression returns a value (e.g. `assertNotNull`,
> which returns its argument) compiles to a non-void method and **never runs**. Use a block body
> (`fun foo() { runBlocking { ... } }`) or end with a `Unit`-returning statement. To catch this class
> of silent gap, compare declared `@Test` counts against the executed counts in
> `build/test-results/test/TEST-*.xml`.

## Adding more tests

Put tests in `src/test/kotlin/com/jitunicornfx/insightidr/mcp/…`, one `…Test.kt` per unit under test.

**Pure logic (no I/O)** — easy wins, cover these first:

- `Config` / `Region` — env parsing, region → base URL, validation (see `ConfigTest.kt`).
- `ToolSupport` — `query()`, `seg()`, argument accessors, `ApiResponse.toToolResult()` (see
  `ToolSupportTest.kt`).

**HTTP-dependent code** (`Rapid7Client` and the `tools/` handlers) needs a stubbed HTTP layer rather
than real network calls. Use **Ktor's `MockEngine`** to assert the request each tool builds (method,
path, query keys like `assignee.email` / `multi-customer`, and JSON body) and to feed canned responses.
Engine-level behaviour that `MockEngine` cannot show, OkHttp's own retries and redirect handling, is
pinned in `Rapid7ClientTest` against `RawServer`, a raw-socket server bound to the loopback address
only (`InetAddress.getLoopbackAddress()`): the real OkHttp engine runs, and nothing but loopback is
contacted.
Sketch:

```kotlin
val engine = MockEngine { request ->
    // assert request.method, request.url.encodedPath, request.url.parameters, request body…
    respond(
        content = """{"data":[]}""",
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )
}
```

`Rapid7Client` takes the engine as a constructor argument for exactly this
(`Rapid7Client(config, engine)`), and `McpTestHarness.kt` wraps it with an in-process MCP client. That
one seam is what the tests of all 146 tools go through.

Registration wiring can be covered with an in-process MCP client (`kotlin-sdk-client`, already a
`testImplementation` dependency): start the server over an in-memory/stdio transport and assert
`tools/list` returns the expected tools.

## The coverage gate

`jacocoTestCoverageVerification` runs from `check`, after `test`, and fails the build below:

| Scope | Counter | Minimum | Measured 2026-12-28 |
|-------|---------|---------|---------------------|
| Whole project | LINE | 93% | 95.2% |
| Whole project | BRANCH | 76% | 79.3% |
| `UpdateInstaller.kt` | LINE | 87% | 88.3% |
| `SpoolStore.kt` | LINE | 87% | 88.5% |
| `UploadPolicy.kt` | LINE | 87% | 89.6% |
| `HttpTransportSecurity.kt` | LINE | 87% | 100% |

The four files are the ones that guard the host - what auto-update installs, what reaches disk, what
is uploaded, and who may reach `--http` - and get a rule each, so one cannot fall while the project
total hides it. The limits were set about two points under the figures measured when the gate was
introduced. On files this small a point is a few lines, so the margins, in covered lines above the
limit, are: `UpdateInstaller.kt` 4 (318 of 360, at least 314 needed), `SpoolStore.kt` 3 (193 of 218,
190 needed) and `UploadPolicy.kt` 1 (43 of 48, 42 needed). Which platform branches run changes on
Linux (see above), so re-check these against the first CI run on `ubuntu-latest`. The rule is a ratchet: **raise a limit when coverage rises;
never lower one to get a change through.**

## Excluding noise (optional)

Coverage counts every class with bytecode, including glue that isn't worth testing (e.g. the `Main`
entry point). To exclude such classes from the **report and the gate**, filter `classDirectories`:

```kotlin
tasks.jacocoTestReport {
    classDirectories.setFrom(
        files(classDirectories.files.map {
            fileTree(it) { exclude("**/MainKt.class") }
        }),
    )
}
```

Keep exclusions minimal and intentional — excluding code doesn't make it tested, it just hides it.

## SonarQube integration

The build sets:

```kotlin
sonar {
    properties {
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile.path,
        )
    }
}
```

`sonar` depends on `jacocoTestReport`, which runs the tests, so one task is enough:

```bash
./gradlew sonar \
  -Dsonar.host.url=https://your-sonarqube \
  -Dsonar.token=YOUR_TOKEN \
  -Dsonar.projectKey=rapid7-insightidr-mcp
```

SonarQube reads the JaCoCo XML (it does not run coverage itself); the task dependency makes sure the
report is fresh. Never commit the Sonar token — pass it via env/CI secret.

## Continuous integration

[`.github/workflows/ci.yml`](../.github/workflows/ci.yml) validates the Gradle wrapper, then runs

```bash
./gradlew check shadowJar --no-build-cache   # tests, the coverage gate, the fat-jar service-file check
```

on `ubuntu-latest` and `windows-latest`, each with JDK 21 and 25, and uploads the test reports when a
job fails. Every action is pinned to a commit SHA, and the job has read-only repository permissions.
It has not run yet.

The XML report and JUnit results under `build/` are the artifacts most CI systems ingest for trend
graphs and PR annotations.
