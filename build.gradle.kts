import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.shadow)
    alias(libs.plugins.sonarqube)
    application
    jacoco
}

group = "com.jitunicornfx.insightidr"
version = "0.4.6"

// ---------------------------------------------------------------------------
// Build-time server identity
//
// `version` above is the single source of truth. This task bakes it — plus the git commit the build
// came from — into a resource that BuildInfo.kt reads at runtime, so the version reported by
// insightidr_server_info, the MCP Implementation block, the update comparison, the outbound
// User-Agent and the spool manifest can never drift from the build that produced them.
// ---------------------------------------------------------------------------

/**
 * Runs a git command and returns its trimmed stdout, or "" for ANY failure: git not installed, not a
 * git checkout, a non-zero exit, or a process that hangs. A missing SHA must never fail the build.
 *
 * A ValueSource rather than a configuration-time exec, so this stays correct if the configuration
 * cache is ever enabled.
 */
abstract class GitOutput : ValueSource<String, GitOutput.Params> {
    interface Params : ValueSourceParameters {
        val projectDir: DirectoryProperty
        val args: ListProperty<String>
    }

    override fun obtain(): String = runCatching {
        val process = ProcessBuilder(listOf("git") + parameters.args.get())
            .directory(parameters.projectDir.get().asFile)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val stdout = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            ""
        } else if (process.exitValue() == 0) {
            stdout.trim()
        } else {
            ""
        }
    }.getOrDefault("")
}

fun gitOutput(vararg args: String): Provider<String> =
    providers.of(GitOutput::class.java) {
        parameters.projectDir.set(layout.projectDirectory)
        parameters.args.set(args.toList())
    }

// Deliberately not `git describe`: it needs tags and fails on a shallow CI clone.
val gitSha: Provider<String> = gitOutput("rev-parse", "--short=12", "HEAD")
val gitCommitTime: Provider<String> = gitOutput("log", "-1", "--format=%cI")
// Untracked files count: sourceSets read the filesystem, not the git index, so a new .kt or resource that
// was never `git add`-ed IS compiled into the jar, and up to 0.4.6 (`--untracked-files=no`) such a build
// still said dirty=false. The pathspec keeps the question to what the build reads, so tool directories
// that are not build inputs (`.kotlin/` session files, `.claude/`, an editor's scratch files) neither
// need a .gitignore entry nor make every build dirty. Ignored paths (build/, .gradle/) never show.
// The pathspec narrows TRACKED changes too: up to 0.4.6 an edit to any tracked file (README.md, docs/,
// .github/, gradlew) made the build dirty, and now only one to a build input does. Deliberate: such an
// edit does not change the jar. Keep this list in step with what the build reads.
val gitStatus: Provider<String> = gitOutput(
    "status", "--porcelain", "--untracked-files=normal", "--",
    "src", "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle",
)

// An empty status also means "no git at all", so only claim dirtiness when there IS a SHA.
val gitDirty: Provider<Boolean> = provider { gitSha.get().isNotEmpty() && gitStatus.get().isNotBlank() }

val generateBuildInfo = tasks.register("generateBuildInfo") {
    group = "build"
    description = "Writes the build-time server identity resource read by BuildInfo.kt."

    val projectVersion = project.version.toString()
    val outputDir = layout.buildDirectory.dir("generated/resources/buildinfo")

    // These four are the ONLY declared inputs, and every one of them is stable across an ordinary
    // rebuild. The generation timestamp written below is deliberately NOT an input: a wall clock as
    // an input would leave this task — and therefore processResources, jar, shadowJar and test —
    // out of date on every single build, turning every build into a full build.
    inputs.property("version", projectVersion)
    inputs.property("gitSha", gitSha)
    inputs.property("gitCommitTime", gitCommitTime)
    inputs.property("gitDirty", gitDirty)
    outputs.dir(outputDir)

    // Capture providers, never `project`, so the action stays configuration-cache safe.
    val sha = gitSha
    val commitTime = gitCommitTime
    val dirty = gitDirty

    doLast {
        val target = outputDir.get().asFile.resolve("META-INF").apply { mkdirs() }
            .resolve("insightidr-mcp-build.properties")
        // Hand-written rather than Properties.store(), which prepends a "#<date>" comment and would
        // put a wall clock into the bytes unconditionally. Every value is drawn from [0-9A-Za-z.:+-]
        // only, so no .properties escaping is needed; BuildInfo re-validates on the way in anyway.
        target.writeText(
            buildString {
                appendLine("# Generated by :generateBuildInfo - do not edit.")
                appendLine("version=$projectVersion")
                sha.get().takeIf { it.isNotEmpty() }?.let { appendLine("git.sha=$it") }
                commitTime.get().takeIf { it.isNotEmpty() }?.let { appendLine("git.commitTime=$it") }
                appendLine("git.dirty=${dirty.get()}")
                appendLine("build.generatedAt=" + Instant.now().truncatedTo(ChronoUnit.SECONDS))
            },
            Charsets.UTF_8,
        )
    }
}

sourceSets.named("main") {
    // Passing the TaskProvider (not a bare path) carries the task dependency, so processResources,
    // jar, shadowJar, `run` and `test` all see the resource without an explicit dependsOn.
    resources.srcDir(generateBuildInfo)
}

dependencies {
    implementation(platform(libs.ktor.bom))

    implementation(libs.mcp.kotlin.server)

    // Command-line interface.
    implementation(libs.clikt)

    // HTTP client used to talk to the InsightIDR REST API. OkHttp (blocking sockets, its own thread
    // pool) rather than CIO: CIO's NIO selector opens a loopback self-pipe (an AF_UNIX socket on
    // recent JDKs) that some locked-down Windows/EDR hosts refuse, crashing the HTTP layer at startup.
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)

    // Only required for the optional --http (Streamable HTTP / SSE) transport.
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.cors)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    // slf4j-simple logs to stderr by default, which keeps stdout clean for the
    // MCP JSON-RPC channel when running over stdio.
    implementation(libs.slf4j.simple)

    testImplementation(kotlin("test"))
    testImplementation(libs.mcp.kotlin.client)

    // Ktor MockEngine lets tests drive the tool handlers without real network calls.
    testImplementation(libs.ktor.client.mock)
    // testApplication drives the --http transport guard end to end without binding a socket.
    testImplementation(libs.ktor.server.test.host)

    // JUnit Platform engine so `useJUnitPlatform()` can actually discover and run tests.
    // JUnit 6 unifies platform/jupiter/vintage under one 6.x version (baseline Java 17+).
    testImplementation(platform(libs.junit.bom))
    testRuntimeOnly(libs.junit.jupiter.engine)
    // Pin the launcher to the same 6.x line so Gradle's test worker matches the engine.
    testRuntimeOnly(libs.junit.platform.launcher)

}

application {
    mainClass.set("com.jitunicornfx.insightidr.mcp.MainKt")
}

// JDK 21 is the oldest runtime this server supports. jvmTarget only fixes the class-file version: on its
// own kotlinc resolves JDK APIs against whichever JDK runs Gradle (no toolchain is declared, so that is
// the builder's JAVA_HOME - JDK 25 on the release workstation), and a call to an API added after 21
// (`Reader.of`, `Stream.gather`, `ScopedValue`, ...) would compile, pass every test on 25 and then fail
// with NoSuchMethodError on a JDK 21 host after auto-update. -Xjdk-release=21 compiles against the JDK 21
// API (the running JDK's ct.sym), so such a call is a compile error instead. A toolchain is deliberately
// not pinned: it would make building need that exact JDK (or Gradle downloading one), and the CI
// workflow runs the suite on 21 and 25 instead.
kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        javaParameters = true
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

// The same rule for javac, should a Java source ever be added (there are none today).
tasks.withType<JavaCompile>().configureEach {
    options.release = 21
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.test {
    useJUnitPlatform()
    // Gradle's own default, written down. Several tests prove that a rendering fits "the heap a test
    // worker has", and say of themselves that in a larger heap they would prove nothing.
    maxHeapSize = "512m"
    // Always refresh the coverage report after the tests run.
    finalizedBy(tasks.jacocoTestReport)
}

jacoco {
    // 0.8.15+ is required to instrument/run under recent JDKs (this project builds on JDK 21+).
    toolVersion = libs.versions.jacoco.get()
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)   // machine-readable; consumed by SonarQube
        html.required.set(true)  // human-readable report
        csv.required.set(false)
    }
}

// Coverage ratchet, run by `check` (and so by `build` and CI). Up to 0.4.6 the minimum was 0.00 and
// nothing ran the task, so a drop went unflagged. Measured 2026-12-28 on the Kotlin 2.5.0 / Ktor 3.6.3
// toolchain (657 tests, JDK 25, Windows): 95.5% line and 78.3% branch over the bundle; UpdateInstaller
// 88.9%, SpoolStore 89.8%, UploadPolicy 89.6% and HttpTransportSecurity 100% line. Each limit sits about
// two points below its measured value: enough margin for the platform-bound branches (POSIX permissions
// run on Linux and macOS, the ACL paths only on Windows) without letting an untested file slip in.
// Re-measured the same day with every fix of this release integrated (740 tests): 95.2% line, 79.3%
// branch; UpdateInstaller 88.3%, SpoolStore 88.5%, UploadPolicy 89.6%, HttpTransportSecurity 100%. On
// files this small "two points" is a few lines: the margins above each per-file limit are 4 covered
// lines for UpdateInstaller (318/360, 314 needed), 3 for SpoolStore (193/218) and 1 for UploadPolicy
// (43/48). Linux runs other platform branches; re-check these after the first CI run there.
// Raise the numbers when coverage rises; never lower one to get a change through.
tasks.jacocoTestCoverageVerification {
    dependsOn(tasks.test)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.93".toBigDecimal()
            }
            limit {
                counter = "BRANCH"
                minimum = "0.76".toBigDecimal()
            }
        }
        // The files that guard the host: what auto-update installs, what reaches disk, what is uploaded,
        // and who may reach the --http transport. Per source file, so one of them cannot fall while the
        // bundle total hides it.
        rule {
            element = "SOURCEFILE"
            includes = listOf(
                "com/jitunicornfx/insightidr/mcp/UpdateInstaller.kt",
                "com/jitunicornfx/insightidr/mcp/SpoolStore.kt",
                "com/jitunicornfx/insightidr/mcp/UploadPolicy.kt",
                "com/jitunicornfx/insightidr/mcp/HttpTransportSecurity.kt",
            )
            limit {
                counter = "LINE"
                minimum = "0.87".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}

// Point SonarQube at the JaCoCo XML report.
sonar {
    properties {
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile.path,
        )
    }
}

// Sonar reads that XML but does not produce it, and its task is not guaranteed to depend on the report
// (unverified for 7.6: the plugin appears only to order itself after test). Depend on it explicitly, so
// `./gradlew sonar` alone cannot upload stale or missing coverage.
tasks.named("sonar") {
    dependsOn(tasks.jacocoTestReport)
}

tasks.shadowJar {
    archiveBaseName.set("rapid7-insightidr-mcp")
    archiveClassifier.set("all")
    archiveVersion.set(project.version.toString())
    mergeServiceFiles()

    // Shadow's default duplicatesStrategy is EXCLUDE, applied BEFORE any transformer sees a file
    // (gradleup.com/shadow/configuration/merging/#handling-duplicates-strategy), so up to 0.4.2
    // mergeServiceFiles() merged nothing. Three runtime jars (mordant-jvm-jna, -ffm and -graal-ffi) each
    // carry META-INF/services/com.github.ajalt.mordant.terminal.TerminalInterfaceProvider; the jar kept
    // the first and listed one provider where the plain classpath lists three (checked 2026-10-13). Only the paths that a
    // transformer handles now let every copy through. Every other path keeps EXCLUDE (first copy wins).
    // Per-file rules like these stop shadowJar being taken from the build cache (same page).
    filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
    // Shadow 9.6.1 also applies its KotlinModuleMetadataTransformer by default. With nothing relocated it
    // copies each .kotlin_module file unchanged and keeps ONE copy per path (the last it is given), so it
    // cannot merge two files of the same name. WARN rather than INCLUDE, so that a clash is logged. On
    // 2026-10-13 no two runtime jars carried the same .kotlin_module path.
    filesMatching("**/*.kotlin_module") { duplicatesStrategy = DuplicatesStrategy.WARN }
    // INCLUDE writes a duplicated file twice when no transformer consumes it; refuse such a jar.
    failOnDuplicateEntries = true

    finalizedBy("verifyShadowJarServiceFiles")
}

/**
 * Checks the built fat jar against the runtime jars it was built from: every provider that any of them
 * lists in a META-INF/services file must be listed in the fat jar's copy of that file. 0.4.2's jar fails
 * it: it lists one of the three TerminalInterfaceProvider implementations and misses two (checked
 * 2026-10-13). Only runtime jars are compared: this project has no service files of its own. A jar
 * that fails is deleted, so that the jar left in build/libs is not one the check rejected; if it cannot
 * be deleted (something holds it open), the failure says so.
 */
tasks.register("verifyShadowJarServiceFiles") {
    group = "verification"
    description = "Checks that the fat jar lists every service provider its runtime jars list."

    val fatJar = tasks.shadowJar.flatMap { it.archiveFile }
    val runtimeJars: FileCollection = configurations.runtimeClasspath.get()
    inputs.file(fatJar)
    inputs.files(runtimeJars)

    doLast {
        // A provider-configuration file lists one class name per line; '#' starts a comment.
        fun providers(zip: ZipFile, entry: ZipEntry): Set<String> =
            zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
                .lineSequence().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.toSet()

        val listed = sortedMapOf<String, MutableSet<String>>()
        runtimeJars.files.filter { it.isFile && it.name.endsWith(".jar") }.forEach { jar ->
            ZipFile(jar).use { zip ->
                zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.startsWith("META-INF/services/") }
                    .forEach { entry -> listed.getOrPut(entry.name) { sortedSetOf() } += providers(zip, entry) }
            }
        }
        val missing = ZipFile(fatJar.get().asFile).use { zip ->
            listed.flatMap { (name, wanted) ->
                val present = zip.getEntry(name)?.let { providers(zip, it) }.orEmpty()
                (wanted - present).map { "$name does not list $it" }
            }
        }
        if (missing.isNotEmpty()) {
            val jar = fatJar.get().asFile
            // A jar something holds open (a running server, on Windows) may not delete; that is said, not hidden.
            val fate = if (jar.delete() || !jar.exists()) "and was deleted" else "and could NOT be deleted: do not use ${jar.name}"
            throw GradleException(
                "The fat jar dropped service providers, $fate:\n  " + missing.joinToString("\n  "),
            )
        }
        logger.lifecycle("verifyShadowJarServiceFiles: ${listed.size} service files, no provider missing.")
    }
}
