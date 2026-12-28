package com.jitunicornfx.insightidr.mcp

import io.ktor.client.*
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.core.remaining
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * Downloads a newer release and installs it over the JAR this server is running from.
 *
 * ## Why this is written defensively
 *
 * This is the one component that installs code. Everything it fetches is remote and therefore
 * attacker-influenceable, so the download is treated as hostile until proven otherwise:
 *
 *  - **The SHA-256 digest published by the GitHub API is mandatory and verified before anything is
 *    installed.** A byte that does not hash to the expected digest is never swapped in.
 *  - **Redirects are followed manually**, one hop at a time, and every hop must be HTTPS on a
 *    GitHub-owned host ([UpdateChecker.isAllowedDownloadUrl]). GitHub serves release binaries via a
 *    redirect to its CDN, so redirects cannot simply be disabled — but they must not be able to
 *    steer the download to an arbitrary host.
 *  - **No credentials are ever sent.** The InsightIDR API key must never leave Rapid7 hosts, and the
 *    releases endpoint is public, so this uses its own unauthenticated client.
 *  - **The payload must be a real JAR** containing this server's entry point before it replaces
 *    anything, so a valid-hash-but-wrong-artifact swap cannot brick the install, and it must report
 *    itself as the version the release tag promised ([embeddedVersion]).
 *  - **Nothing throws.** Every failure degrades to an [Outcome] describing what happened.
 *
 * ## Residual risk (deliberately documented, not solved here)
 *
 * The digest is fetched from the same GitHub API response that advertises the download. That
 * defends against a corrupted or tampered *download* (CDN compromise, an interception of the asset
 * fetch, truncation), but **not** against an attacker who controls the GitHub release itself — a
 * repository or account compromise would serve a matching digest for malicious bytes. Defending
 * against that requires signature verification against a pinned public key, which this project does
 * not yet publish. Operators who cannot accept that residual risk should disable automatic
 * installation ([Config.ENV_DISABLE_AUTO_UPDATE] or `--no-auto-update`) and update manually.
 */
object UpdateInstaller {

    /** Generous ceiling for the whole download; a ~19MB artifact over a slow link still fits. */
    const val DOWNLOAD_TIMEOUT_MS = 300_000L

    /** Maximum redirect hops followed while resolving a release asset to its CDN location. */
    const val MAX_REDIRECTS = 5

    /** Suffix for the staged download sitting beside the installed JAR. */
    const val STAGED_SUFFIX = ".new"

    /** Suffix for the pre-swap backup of the ORIGINAL JAR, kept so a failed write can be undone. */
    const val BACKUP_SUFFIX = ".bak"

    /** Sidecar used to serialise installation across processes launched from the same JAR. */
    const val LOCK_SUFFIX = ".update.lock"

    /**
     * Age past which an orphaned update sidecar is treated as abandoned debris rather than a file an
     * in-flight install might still be using. Comfortably longer than any real download.
     */
    const val STALE_SIDECAR_MILLIS = 60L * 60L * 1000L

    /** What happened, for logging and for the notification sent to the MCP client. */
    sealed interface Outcome {
        /** The new JAR is installed at the original path; the new code activates on restart. */
        data class Installed(val version: String, val path: String) : Outcome

        /**
         * The new JAR was downloaded and verified, but the running JVM holds the target file such
         * that it cannot be replaced yet. It is staged at [stagedPath] and will be swapped in when
         * this process exits — at which point [sha256] is re-checked against the file on disk, so a
         * staged file that changed in the meantime is never installed.
         */
        data class Staged(
            val version: String,
            val stagedPath: String,
            val sha256: String,
            /**
             * SHA-256 of the installed JAR at the moment this was staged, or null if it could not be
             * read. The swap happens when the process exits, which can be days later; if the installed
             * JAR is no longer this, someone else has updated it since and this copy is stale.
             */
            val replacesSha256: String? = null,
        ) : Outcome

        /** Nothing was installed. [reason] is server-authored text, never remote content. */
        data class Failed(val reason: String) : Outcome

        /** Automatic installation is switched off, or there is nothing to install. */
        data object Skipped : Outcome
    }

    /** SHA-256 of a file **as it exists on disk**, or null if it cannot be read. */
    internal fun sha256Of(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().toHex()
    }.getOrNull()

    /**
     * Whether [osName] (the `os.name` system property) is Windows, which decides how the install lock
     * file is cleaned up. A pure function of its argument, so the POSIX answer can be tested on the
     * Windows machine that is the only place this project's tests ever run.
     */
    internal fun isWindows(osName: String?): Boolean = osName.orEmpty().startsWith("Windows", ignoreCase = true)

    /** Sidecar on which every server started from a JAR holds a shared lock for as long as it runs. */
    const val IN_USE_SUFFIX = ".inuse"

    /**
     * Longest [markInUse] waits for a sibling's in-place rewrite to finish. The rewrite holds the
     * marker exclusively for one backup copy, one write and a few SHA-256 passes of a ~19 MB JAR, about
     * a second (estimated, not measured); this leaves room for a slow disk or an antivirus scan.
     */
    const val IN_USE_WAIT_MILLIS = 30_000L

    /** Pause between [markInUse]'s attempts while a sibling holds the marker exclusively. */
    private const val IN_USE_RETRY_MILLIS = 100L

    /**
     * Open the in-use marker beside [target]: read-write, creating it, or - when it exists but this
     * account may not write it (another OS user made it) - read-only, which is still enough for a
     * SHARED lock. Null when neither works.
     */
    private fun openMarker(marker: File, allowReadOnly: Boolean): RandomAccessFile? =
        try {
            RandomAccessFile(marker, "rw")
        } catch (e: FileNotFoundException) {
            if (allowReadOnly && marker.isFile) runCatching { RandomAccessFile(marker, "r") }.getOrNull() else null
        } catch (e: SecurityException) {
            null
        }

    /**
     * Declare that this process is running from [target], until the returned handle is closed.
     *
     * Where the JAR cannot be swapped atomically (Windows), an update is applied by rewriting its bytes
     * in place as a process exits. But OTHER processes started from the same JAR - one per MCP client
     * is the normal stdio deployment - still have it open and load classes from it lazily: rewrite it
     * underneath them and their next first-time class load is a ZipException or NoClassDefFoundError
     * in the middle of someone's investigation. So every server holds a SHARED lock on a sidecar, and
     * the rewrite only happens when it can take that lock EXCLUSIVELY, i.e. when nobody else is running
     * ([withSoleUse]). The file is 0 bytes and is never deleted, for the reasons given at
     * [withInstallLock].
     *
     * The only exclusive holder is a sibling's [withSoleUse], i.e. a rewrite in progress. A server
     * that starts at that moment retries every 100 ms for up to [waitMillis], and if it had to wait
     * at all it says so on stderr: the JAR it started from was being replaced, so it should be
     * restarted. Until 2026-12-28 it tried once and went on WITHOUT a marker for the rest of its
     * life, so a later sibling's swap could rewrite the JAR underneath it.
     *
     * Returns null if the marker could not be taken - the file cannot be opened at all, this JVM
     * already holds a lock on it, or the rewrite outlasted [waitMillis] (said on stderr). That only
     * costs the protection.
     *
     * Keep a strong reference to the result: an unreachable RandomAccessFile is closed by its cleaner,
     * and the lock goes with it.
     */
    internal fun markInUse(
        target: File,
        waitMillis: Long = IN_USE_WAIT_MILLIS,
        log: (String) -> Unit = { System.err.println(it) },
    ): AutoCloseable? {
        val file = openMarker(File(target.parentFile, target.name + IN_USE_SUFFIX), allowReadOnly = true)
            ?: return null
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis)
        var waited = false
        while (true) {
            val lock = try {
                file.channel.tryLock(0, Long.MAX_VALUE, true)
            } catch (e: OverlappingFileLockException) {
                bestEffort { file.close() }
                return null // this JVM already holds it; nothing another process does will change that
            } catch (e: Exception) {
                bestEffort { file.close() }
                return null // an I/O error, or a channel the lock cannot be taken on
            }
            if (lock != null) {
                if (waited) {
                    log(
                        "[insightidr-mcp] Another server was updating ${target.name} while this one started. " +
                            "Restart this server so that it runs the updated JAR from a consistent copy.",
                    )
                }
                return AutoCloseable { bestEffort { file.close() } }
            }
            if (System.nanoTime() - deadline >= 0) {
                bestEffort { file.close() }
                log(
                    "[insightidr-mcp] WARNING: ${target.name} stayed locked by another server's update for " +
                        "${waitMillis / 1000} s, so this server runs without its in-use marker and a later " +
                        "update may rewrite the JAR underneath it. Restart it once the update has finished.",
                )
                return null
            }
            waited = true
            try {
                Thread.sleep(IN_USE_RETRY_MILLIS)
            } catch (e: InterruptedException) {
                bestEffort { file.close() }
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    /**
     * Run [block] only if no OTHER process holds [markInUse] on [target]; null if one does, or if
     * that cannot be ruled out. This process must have closed its own marker first. The exclusive
     * lock is held for the whole of [block]; a server starting meanwhile waits for it in [markInUse].
     *
     * A marker that EXISTS but cannot be opened read-write - another OS user created it, and this
     * one may write the JAR but not the marker - is treated as "maybe in use": null. Only a marker
     * that does not exist and cannot be made (a directory this account cannot create files in) lets
     * [block] run unchecked, since then nobody else can have made one either. Until 2026-12-28 any
     * failure to open it ran [block], rewriting a shared JAR under another user's running server.
     */
    internal inline fun <T> withSoleUse(target: File, block: () -> T): T? {
        val marker = File(target.parentFile, target.name + IN_USE_SUFFIX)
        val file = try {
            RandomAccessFile(marker, "rw")
        } catch (e: IOException) {
            return if (marker.exists()) null else block()
        } catch (e: SecurityException) {
            return null
        }
        try {
            val lock = try {
                file.channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                null // held within this same JVM
            } catch (e: IOException) {
                null
            }
            return if (lock == null) null else block()
        } finally {
            try {
                file.close()
            } catch (e: IOException) {
            }
        }
    }

    /** Whether this JVM is running on Windows. */
    internal val IS_WINDOWS: Boolean = isWindows(System.getProperty("os.name"))

    /**
     * The outcome of [withInstallLock]. The three cases are kept apart because they mean different
     * things to an operator: [Contended] is normal and transient, [Unavailable] is a broken install
     * directory that will not fix itself.
     */
    internal sealed interface LockResult<out T> {
        /** The lock was held for the whole of the block, which returned [value]. */
        data class Acquired<T>(val value: T) : LockResult<T>

        /** Another process (or another thread of this one) holds the lock. The block did not run. */
        data object Contended : LockResult<Nothing>

        /**
         * The lock file could not be opened or locked at all — typically a read-only install
         * directory. The block did not run. [reason] is server-authored and names the lock file
         * only, never its directory.
         */
        data class Unavailable(val reason: String) : LockResult<Nothing>
    }

    /**
     * Run [block] while holding an exclusive lock on a sidecar beside [target].
     *
     * The staging file and the target JAR are machine-wide resources: the usual stdio deployment
     * starts one JVM per MCP client from the same JAR path, so an in-process flag cannot serialise
     * them. Everything from download through swap runs inside this lock.
     *
     * Whatever [block] throws — cancellation included — propagates, after the lock is released.
     * `inline`, so a suspending caller can suspend inside the block; the lock belongs to the process
     * rather than to a thread, so resuming on a different thread is harmless.
     *
     * ## Cleaning up the lock file
     *
     * The file is 0 bytes and inert: a leftover one never blocks a later acquisition, because the OS
     * drops the lock when its holder exits, however it exits. Removing it is purely cosmetic, so it
     * is only done where it cannot do harm:
     *
     *  - **Windows:** deleted once our handle is closed. The JDK opens files without
     *    `FILE_SHARE_DELETE`, so the delete is refused while *any* process still has the file open
     *    (measured). It therefore cannot remove a lock that is in use: it either removes a file
     *    nobody holds, or fails.
     *  - **POSIX:** never deleted. `unlink()` ignores open descriptors and `fcntl` locks, so it would
     *    succeed against a file a newcomer has already opened and locked; the next arrival then
     *    creates a fresh file at the same path, locks *that*, and two installs run at once. This
     *    cannot be fenced from Java: telling "the file I opened" from "the file now at this path"
     *    needs `fstat` on the descriptor, and the JDK only reads attributes by path — which races
     *    with exactly the unlink it is meant to detect.
     *
     * The platform is passed as [osName] rather than as a ready-made boolean, so that the decision
     * itself - not just each of its outcomes - runs under test: a default of "delete" could
     * otherwise be reintroduced and pass every test on Windows, where deleting is correct.
     */
    internal inline fun <T> withInstallLock(
        target: File,
        osName: String? = System.getProperty("os.name"),
        block: () -> T,
    ): LockResult<T> {
        val deleteOnRelease = isWindows(osName)
        val lockFile = File(target.parentFile, target.name + LOCK_SUFFIX)
        val raf = try {
            RandomAccessFile(lockFile, "rw")
        } catch (e: IOException) {
            return LockResult.Unavailable("could not open ${lockFile.name} in the install directory")
        } catch (e: SecurityException) {
            return LockResult.Unavailable("not permitted to open ${lockFile.name} in the install directory")
        }
        // Set only once we actually hold the lock, so a contended caller never deletes the file.
        var acquired = false
        try {
            val lock = try {
                raf.channel.tryLock()
            } catch (e: OverlappingFileLockException) {
                null // held by another thread of this same JVM
            } catch (e: IOException) {
                return LockResult.Unavailable("could not lock ${lockFile.name} in the install directory")
            }
            if (lock == null) return LockResult.Contended
            acquired = true
            return LockResult.Acquired(block())
        } finally {
            // Closing the file closes its channel, which releases the lock.
            try {
                raf.close()
            } catch (e: IOException) {
            }
            // Strictly after the close: see "Cleaning up the lock file" above.
            if (acquired && deleteOnRelease) lockFile.delete()
        }
    }

    /**
     * Locate the JAR this JVM is running from, or null when not running from a JAR (e.g. tests and
     * `gradle run`, where the code source is a directory). A null result disables installation:
     * there is no single file to replace.
     */
    internal fun runningJar(): File? {
        val source = runCatching {
            UpdateInstaller::class.java.protectionDomain?.codeSource?.location?.toURI()
        }.getOrNull() ?: return null
        val file = runCatching { File(source) }.getOrNull() ?: return null
        return file.takeIf { it.isFile && it.name.endsWith(".jar", ignoreCase = true) }
    }

    /**
     * Delete this JAR's abandoned staged downloads (`<jar>.<n>.new`, ~20 MB each) left behind by
     * processes that were killed before they could finish or apply an update.
     *
     * Best-effort and never throws. Only files older than [olderThanMillis] are removed, so a
     * download a concurrent install is still writing is left alone.
     *
     * Two sidecars are deliberately NOT swept:
     *  - the install lock (`<jar>.update.lock`). It is 0 bytes and inert, and its age says nothing
     *    about whether it is held — nothing is ever written to it, so a lock held right now can carry
     *    an mtime from months ago. On POSIX, sweeping a held one silently ends mutual exclusion; see
     *    [withInstallLock].
     *  - the pre-swap backup (`<jar>.bak`), an operator's recovery copy after a failed write.
     *
     * The running JAR has no sidecar suffix and is never a candidate.
     */
    fun sweepStaleSidecars(
        target: File,
        olderThanMillis: Long = STALE_SIDECAR_MILLIS,
        now: Long = System.currentTimeMillis(),
    ) {
        val dir = target.parentFile ?: return
        val prefix = target.name + "."
        sweepOlderThan(dir, olderThanMillis, now) { name -> name.startsWith(prefix) && name.endsWith(STAGED_SUFFIX) }
    }

    /** Longest close() waits for a heartbeat tick already in progress. A tick is one setLastModified call. */
    private const val HEARTBEAT_STOP_WAIT_MILLIS = 2_000L

    /** Name of the daemon thread that keeps a staged download alive; see [keepStagedFresh]. */
    internal const val HEARTBEAT_THREAD_NAME = "insightidr-mcp-stage-heartbeat"

    /**
     * Re-stamp [staged]'s modification time, so [sweepStaleSidecars] run by ANOTHER process started
     * from the same JAR keeps seeing it as in use. Returns false when the file is no longer there,
     * which is the caller's cue that the staged update has been lost.
     */
    internal fun touchStaged(staged: File, now: Long = System.currentTimeMillis()): Boolean {
        if (!staged.isFile) return false
        bestEffort { staged.setLastModified(now) }
        return true
    }

    /**
     * Keep a staged download alive until this process exits and applies it.
     *
     * A staged file is not applied until its process *exits* — for a long-running `--http` server
     * that is days away, not the length of a download. Meanwhile every other server started from the
     * same JAR runs [sweepStaleSidecars] at startup and deletes any `.new` older than
     * [STALE_SIDECAR_MILLIS]. Without this, a second instance starting an hour later silently
     * destroys the first one's pending update, which then goes on reporting "restart to apply".
     *
     * Two defences, because neither covers every platform:
     *  - a **heartbeat** re-stamps the mtime every [intervalMillis] (a sixth of the sweep threshold,
     *    so five consecutive ticks would have to be missed). This is what protects the file on POSIX.
     *  - with [pin], the file is held open for reading. The JDK opens without `FILE_SHARE_DELETE`, so
     *    on Windows another process's delete is refused outright. On POSIX it changes nothing.
     *
     * The tick doubles as a monitor: if the file is gone anyway, [onLost] runs once and the
     * heartbeat stops. Runs on a daemon thread of its own rather than a coroutine — it has to
     * outlive every session scope, and must never be the thing keeping the JVM alive.
     *
     * Close the returned handle BEFORE applying or deleting the staged file: on Windows the pin
     * blocks this process's own delete too.
     */
    internal fun keepStagedFresh(
        staged: File,
        intervalMillis: Long = STALE_SIDECAR_MILLIS / 6,
        pin: Boolean = true,
        onLost: () -> Unit,
    ): AutoCloseable {
        val pinned = if (pin) runCatching { RandomAccessFile(staged, "r") }.getOrNull() else null
        val scheduler = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, HEARTBEAT_THREAD_NAME).apply { isDaemon = true }
        }
        val reported = AtomicBoolean(false)
        scheduler.scheduleWithFixedDelay(
            {
                if (!touchStaged(staged) && reported.compareAndSet(false, true)) {
                    bestEffort(onLost)
                    scheduler.shutdown()
                }
            },
            intervalMillis,
            intervalMillis,
            TimeUnit.MILLISECONDS,
        )
        return AutoCloseable {
            scheduler.shutdownNow()
            // Wait for a tick that is already running. Without this, close() can return while the
            // heartbeat is still about to re-stamp the file - and what follows close() is the
            // shutdown swap, which overwrites and deletes it.
            bestEffort { scheduler.awaitTermination(HEARTBEAT_STOP_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
            bestEffort { pinned?.close() }
        }
    }

    /**
     * Verify [file] is a genuine JAR that carries this server's entry point.
     *
     * A correct hash only proves the bytes match what GitHub advertised; it does not prove they are
     * *this program*. Checking for the main class stops a well-formed but wrong artifact from being
     * installed and leaving an unstartable server behind.
     */
    internal fun looksLikeServerJar(file: File): Boolean = runCatching {
        ZipFile(file).use { zip ->
            zip.getEntry("com/jitunicornfx/insightidr/mcp/MainKt.class") != null
        }
    }.getOrDefault(false)

    /** Largest build-info entry read from a downloaded JAR. The real one is a few hundred bytes. */
    private const val MAX_BUILD_INFO_BYTES = 16 * 1024

    /**
     * The version [file] reports about itself in its generated build-info resource
     * ([BuildInfo.RESOURCE_PATH]), validated by [BuildInfo.parse]; null when the JAR has no such
     * entry or it does not hold a valid version.
     *
     * The release TAG is what made an update count as newer, but nothing tied the attached JAR to
     * it: a `-all.jar` built before the version bump, or an older one uploaded by mistake, was
     * installed and announced as the tag's version. After the restart the server reported the old
     * version, saw the tag as newer again, and reinstalled the same bytes on every start - or, for a
     * stale artifact, silently downgraded. Every release JAR from 0.4.0 on carries the entry (checked
     * 2026-12-28 against the 0.4.0, 0.4.1 and 0.4.2 jars).
     */
    internal fun embeddedVersion(file: File): String? = runCatching {
        ZipFile(file).use { zip ->
            // ZIP entry names have no leading slash; the classpath resource path does.
            val entry = zip.getEntry(BuildInfo.RESOURCE_PATH.removePrefix("/")) ?: return@use null
            val bytes = zip.getInputStream(entry).use { it.readNBytes(MAX_BUILD_INFO_BYTES + 1) }
            if (bytes.size > MAX_BUILD_INFO_BYTES) return@use null
            val props = Properties().apply { load(bytes.inputStream().reader(Charsets.UTF_8)) }
            BuildInfo.parse(props).takeIf { it.fromGeneratedResource }?.version
        }
    }.getOrNull()

    /** Whether [file]'s [embeddedVersion] is [version]: the same release, `+build` metadata aside. */
    internal fun reportsVersion(file: File, version: String): Boolean =
        embeddedVersion(file)?.let { UpdateChecker.compareVersions(it, version) == 0 } ?: false

    /**
     * Download [asset], following GitHub's CDN redirect by hand with a host allow-list at every hop,
     * and write it to [destination]. Returns the SHA-256 of the bytes actually written, or null on
     * any failure. The stream is hashed and size-capped as it is written, so an over-long or
     * truncated response never reaches the verification step with a passing digest.
     */
    internal suspend fun downloadTo(
        asset: UpdateChecker.ReleaseAsset,
        destination: File,
        engine: HttpClientEngine? = null,
    ): String? = runCatching {
        val http = if (engine != null) HttpClient(engine) { configure() } else HttpClient(OkHttp) { configure() }
        http.use { client ->
            var url = asset.downloadUrl
            // One request for the asset itself, plus at most MAX_REDIRECTS hops after it.
            repeat(MAX_REDIRECTS + 1) {
                if (!UpdateChecker.isAllowedDownloadUrl(url)) return null
                // execute { }, not get(): get() buffers the ENTIRE body in memory before returning, so
                // the size cap below would only ever see bytes that had already been accepted - a
                // chunked multi-gigabyte answer is an OutOfMemoryError in a server handling tool calls.
                val hop = client.prepareGet(url) {
                    header(HttpHeaders.Accept, "application/octet-stream")
                    header(HttpHeaders.UserAgent, "$SERVER_NAME/$SERVER_VERSION")
                }.execute { response ->
                    if (response.status.value in 300..399) Hop.Redirect(response.headers[HttpHeaders.Location])
                    else Hop.Final(streamVerified(response, asset, destination))
                }
                when (hop) {
                    is Hop.Final -> return hop.digest
                    // Follow the CDN hop ourselves so the allow-list is re-checked for the target.
                    is Hop.Redirect -> url = hop.location ?: return null
                }
            }
            null // still being redirected after MAX_REDIRECTS hops
        }
    }.getOrElse { failure ->
        // The caller's own cancellation is not a failed download; see UpdateChecker.check.
        if (failure is CancellationException) currentCoroutineContext().ensureActive()
        null
    }

    /** What one request in the redirect chain turned out to be. */
    private sealed interface Hop {
        data class Redirect(val location: String?) : Hop
        data class Final(val digest: String?) : Hop
    }

    /**
     * Write a final (non-redirect) [response] to [destination], hashing and size-capping it as it
     * streams. Returns the SHA-256 of exactly the bytes written, or null when the response is not a
     * success or its length disagrees with what the release advertised.
     */
    private suspend fun streamVerified(
        response: HttpResponse,
        asset: UpdateChecker.ReleaseAsset,
        destination: File,
    ): String? {
        if (response.status.value !in 200..299) return null
        val declared = response.contentLength()
        if (declared != null && declared > asset.sizeBytes) return null

        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        val channel = response.bodyAsChannel()
        FileOutputStream(destination).use { file ->
            val out = file.buffered()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read == -1) break
                if (read == 0) continue
                written += read
                // Hard-stop a response that exceeds the advertised size rather than buffering an
                // unbounded stream to disk.
                if (written > asset.sizeBytes) return null
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
            }
            out.flush()
            // On disk, not merely in the page cache, before anything is renamed over the JAR.
            bestEffort { file.fd.sync() }
        }
        if (written != asset.sizeBytes) return null
        return digest.digest().toHex()
    }

    /**
     * Give [to] the POSIX permissions of [from]. Returns whether anything was applied: on a
     * filesystem without POSIX permissions (Windows) there is nothing to copy, and that is fine.
     */
    internal fun copyPermissions(from: File, to: File): Boolean = runCatching {
        Files.setPosixFilePermissions(to.toPath(), Files.getPosixFilePermissions(from.toPath()))
        true
    }.getOrDefault(false)

    /**
     * Replace [target] with [staged].
     *
     * Prefers an atomic move, which on POSIX swaps the directory entry while the running JVM keeps
     * reading the old inode through its open handle — the safe case. Windows refuses to rename or
     * move over a JAR the current JVM is running from (measured), so there the move fails and the
     * caller falls back to swapping at shutdown.
     */
    internal fun tryAtomicSwap(staged: File, target: File): Boolean = runCatching {
        Files.move(staged.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        true
    }.getOrElse { error ->
        if (error is AtomicMoveNotSupportedException) {
            runCatching {
                Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            }.getOrDefault(false)
        } else {
            false
        }
    }

    /**
     * Overwrite [target]'s contents in place from [staged], keeping a backup so a partial write can
     * be rolled back.
     *
     * This is the Windows path and is intended for **JVM shutdown**, as the very last step: rewriting
     * the bytes of a JAR a running JVM has open breaks any class it loads from it afterwards (the JDK
     * keeps the old central directory and reads the new bytes at old offsets). Nothing in the JVM
     * makes that moment safe by itself - shutdown hooks run concurrently, in no set order - so the
     * caller must order it: Main's [ShutdownSequence] runs it only after the HTTP engine has stopped,
     * the transport's own teardown has finished and the client is closed. Returns true only when the
     * new contents are fully in place.
     */
    internal fun overwriteInPlace(staged: File, target: File, expectedSha256: String): Boolean {
        val backup = File(target.parentFile, target.name + BACKUP_SUFFIX)

        // Capture the ORIGINAL before touching it — this is the only copy of the currently working
        // server, and it is what a failed write must be rolled back to.
        val backedUp = runCatching { target.copyTo(backup, overwrite = true) }.isSuccess &&
            backup.length() == target.length()
        if (!backedUp) {
            System.err.println("[insightidr-mcp] Could not back up ${target.name}; refusing to overwrite it.")
            return false
        }

        /** Stream [source] over [destination]'s existing path (truncating open, never unlink). */
        fun writeOver(source: File, destination: File): Boolean = runCatching {
            source.inputStream().buffered().use { input ->
                // Truncating open() on the existing path is permitted on Windows even while the JVM
                // holds the JAR, unlike rename/move — and it keeps the path's identity intact.
                FileOutputStream(destination).use { file ->
                    val output = file.buffered()
                    input.copyTo(output)
                    output.flush()
                    // Forced to disk BEFORE the caller deletes the backup. Verified from the page cache
                    // and then lost to a power cut, the JAR would be garbage with no .bak to restore.
                    file.fd.sync()
                }
            }
            true
        }.getOrDefault(false)

        val wrote = writeOver(staged, target)
        // Trust nothing: confirm the bytes now on disk are exactly what was verified.
        if (wrote && sha256Of(target) == expectedSha256) {
            bestEffort { backup.delete() }
            bestEffort { staged.delete() }
            return true
        }

        // The write failed or produced the wrong bytes. First: was the JAR touched at all? If it could
        // not even be opened for writing (read-only attribute, an antivirus handle) it is exactly as
        // it was, and "could not be restored - recover it from the backup" would be a false alarm
        // telling the operator to repair a file that is fine.
        val backupSha = sha256Of(backup)
        if (backupSha != null && sha256Of(target) == backupSha) {
            System.err.println(
                "[insightidr-mcp] Could not write to ${target.name}, so the update was not applied. The installed " +
                    "JAR is unchanged. Check that it is not read-only or held open by another program.",
            )
            bestEffort { backup.delete() }
            return false
        }

        // It was changed. Restore the original in place, and KEEP the backup and the staged file
        // either way so an operator always has something to recover from.
        val restored = writeOver(backup, target) && backupSha != null && sha256Of(target) == backupSha
        System.err.println(
            if (restored) {
                "[insightidr-mcp] Update write failed; restored the previous ${target.name}. " +
                    "A copy remains at ${backup.absolutePath}."
            } else {
                "[insightidr-mcp] Update write failed AND the original could not be restored. " +
                    "Recover ${target.absolutePath} from ${backup.absolutePath} before restarting."
            },
        )
        return false
    }

    /**
     * Download, verify and install [result]'s asset over the running JAR.
     *
     * Returns an [Outcome] describing what happened; never throws. When the target cannot be
     * replaced while running (Windows), the verified download is left staged and
     * [installStagedAtShutdown] completes the swap as the JVM exits.
     */
    suspend fun install(
        result: UpdateChecker.Result,
        engine: HttpClientEngine? = null,
        targetJar: File? = runningJar(),
    ): Outcome = withContext(Dispatchers.IO) {
        val version = result.latestVersion ?: return@withContext Outcome.Skipped
        val asset = result.asset
            ?: return@withContext Outcome.Failed("release $version publishes no verifiable .jar asset")
        val target = targetJar
            ?: return@withContext Outcome.Failed("not running from a .jar, so there is nothing to replace")

        // Serialise the whole download-verify-swap against other processes started from this JAR.
        val locked = try {
            withInstallLock(target) { downloadVerifyAndSwap(version, asset, target, engine) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // "Never throws" is this function's contract. The text is fixed because an exception
            // message raised in here could carry a filesystem path.
            return@withContext Outcome.Failed("installing $version failed unexpectedly")
        }
        when (locked) {
            is LockResult.Acquired -> locked.value
            LockResult.Contended -> Outcome.Failed("another process is already installing an update")
            is LockResult.Unavailable -> Outcome.Failed("could not take the install lock: ${locked.reason}")
        }
    }

    /**
     * The body of [install], run while holding the install lock. The staged file is removed on every
     * path that does not hand it on: a refusal, an exception, or cancellation mid-download.
     */
    private suspend fun downloadVerifyAndSwap(
        version: String,
        asset: UpdateChecker.ReleaseAsset,
        target: File,
        engine: HttpClientEngine?,
    ): Outcome {
        // The JAR on disk is already this release (a sibling installed it since this server started,
        // and a restart has not happened yet). Downloading ~19 MB to write the same bytes again is
        // pointless; the release is installed, and the restart is still what runs it.
        if (sha256Of(target).equals(asset.sha256, ignoreCase = true)) {
            return if (reportsVersion(target, version)) {
                Outcome.Installed(version, target.absolutePath)
            } else {
                Outcome.Failed(versionMismatch(version))
            }
        }
        // A unique staging file, created exclusively: two processes can never share one, and a
        // pre-existing file left by someone else is never adopted or deleted.
        val staged = runCatching {
            Files.createTempFile(target.parentFile.toPath(), "${target.name}.", STAGED_SUFFIX)
        }.getOrNull()?.toFile() ?: return Outcome.Failed("could not create a staging file next to ${target.name}")

        fun fail(reason: String): Outcome {
            bestEffort { staged.delete() }
            return Outcome.Failed(reason)
        }

        try {
            val streamedDigest = downloadTo(asset, staged, engine)
                ?: return fail("download of $version failed or exceeded its advertised size")

            // Two checks, deliberately: the streamed digest catches a tampered/truncated transfer,
            // and re-hashing the file catches anything that touched it after it was written. The
            // value that authorises the swap is always computed from the bytes on disk.
            if (!streamedDigest.equals(asset.sha256, ignoreCase = true)) {
                return fail("SHA-256 mismatch for $version — refusing to install")
            }
            val onDisk = sha256Of(staged)
            if (onDisk == null || !onDisk.equals(asset.sha256, ignoreCase = true)) {
                return fail("staged $version does not match its published SHA-256 — refusing to install")
            }
            if (!looksLikeServerJar(staged)) {
                return fail("downloaded $version is not a valid server JAR — refusing to install")
            }
            if (!reportsVersion(staged, version)) return fail(versionMismatch(version))

            // createTempFile makes the staged file rw------- on POSIX, and the move would carry that
            // mode onto the installed JAR: the next user to launch it gets "Unable to access jarfile".
            copyPermissions(from = target, to = staged)
            return if (tryAtomicSwap(staged, target)) {
                Outcome.Installed(version, target.absolutePath)
            } else {
                Outcome.Staged(version, staged.absolutePath, asset.sha256, replacesSha256 = sha256Of(target))
            }
        } catch (e: Throwable) {
            bestEffort { staged.delete() }
            throw e
        }
    }

    /**
     * The [Outcome.Failed] reason for a JAR that does not report itself as [version]. Fixed text: the
     * embedded value is remote content, and a Failed reason never carries any.
     */
    private fun versionMismatch(version: String) =
        "the $version release JAR reports a different version, or none — refusing to install"

    /**
     * Classes [installStagedAtShutdown] may need once the JAR is being rewritten, loaded while it is
     * still intact. Anything loaded later comes from the new bytes through the old central directory
     * and fails. Most of the path has already run by then (hashing, the backup copy), so this is
     * insurance for what runs only after the write; `UpdateInstallerTest` checks every name resolves.
     */
    internal val SWAP_PATH_CLASSES = listOf(
        "com.jitunicornfx.insightidr.mcp.UpdateInstaller\$LockResult\$Acquired",
        "com.jitunicornfx.insightidr.mcp.UpdateInstaller\$LockResult\$Contended",
        "com.jitunicornfx.insightidr.mcp.UpdateInstaller\$LockResult\$Unavailable",
        "kotlin.io.ByteStreamsKt",
        "kotlin.io.CloseableKt",
        "kotlin.io.FilesKt",
    )

    /** Load [SWAP_PATH_CLASSES]. Best-effort: a missing one costs only the insurance. */
    private fun preloadSwapPath() {
        val loader = UpdateInstaller::class.java.classLoader
        SWAP_PATH_CLASSES.forEach { name -> bestEffort { Class.forName(name, true, loader) } }
    }

    /**
     * Complete a [Outcome.Staged] install as the JVM exits. The caller must make this the last thing
     * the process does (see [overwriteInPlace]). Best-effort, but never silent: an update that was
     * promised and then not applied is said so on stderr, since nothing else will ever mention it.
     */
    fun installStagedAtShutdown(
        staged: File,
        target: File,
        expectedSha256: String,
        /** [Outcome.Staged.replacesSha256]: what the installed JAR was when this update was staged. */
        replacesSha256: String?,
        /** [Outcome.Staged.version]: what the staged JAR must report itself as. */
        expectedVersion: String,
    ): Boolean {
        preloadSwapPath()
        if (!staged.isFile) {
            System.err.println(
                "[insightidr-mcp] The staged update is no longer on disk, so nothing was applied. " +
                    "It will be downloaded again on the next start.",
            )
            return false
        }
        // The staged file has been sitting on disk for the whole session, so re-verify it against
        // the digest that authorised it. looksLikeServerJar is an anti-brick sanity check, never the
        // integrity gate — any ZIP carrying the right entry name would satisfy it.
        val onDisk = sha256Of(staged)
        if (onDisk == null || !onDisk.equals(expectedSha256, ignoreCase = true)) {
            System.err.println("[insightidr-mcp] Staged update no longer matches its verified digest; discarding it.")
            bestEffort { staged.delete() }
            return false
        }
        if (!looksLikeServerJar(staged)) {
            System.err.println("[insightidr-mcp] Staged update is not a valid server JAR; discarding it.")
            bestEffort { staged.delete() }
            return false
        }
        // Checked at download time already, and the digest above pins the bytes, so this cannot fail
        // for a file staged by install(). Repeated because this function can be handed any file.
        if (!reportsVersion(staged, expectedVersion)) {
            System.err.println("[insightidr-mcp] Staged update does not report itself as $expectedVersion; discarding it.")
            bestEffort { staged.delete() }
            return false
        }
        // Only swap when no other process from this JAR is mid-install. Anything other than a clean
        // acquisition leaves the staged file in place for the next start.
        val locked = runCatching {
            withInstallLock(target) {
                when {
                    // Staged days ago against a JAR that has since been replaced - by a sibling that
                    // installed something NEWER. Writing this copy over it would be a silent downgrade,
                    // possibly past a security fix.
                    replacesSha256 != null && sha256Of(target) != replacesSha256 -> {
                        System.err.println(
                            "[insightidr-mcp] ${target.name} has changed since this update was staged (another " +
                                "instance updated it), so the staged copy is stale and was discarded.",
                        )
                        bestEffort { staged.delete() }
                        false
                    }

                    else -> withSoleUse(target) { overwriteInPlace(staged, target, expectedSha256) } ?: run {
                        System.err.println(
                            "[insightidr-mcp] Other servers may still be running from ${target.name} (or its " +
                                "${IN_USE_SUFFIX} marker could not be checked), so it was not rewritten underneath " +
                                "them. The update will be fetched again on a later start.",
                        )
                        false
                    }
                }
            }
        }.getOrNull()
        return (locked as? LockResult.Acquired)?.value ?: false
    }

    private fun HttpClientConfig<*>.configure() {
        expectSuccess = false
        // Redirects are resolved manually so the host allow-list applies to every hop.
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = DOWNLOAD_TIMEOUT_MS
            connectTimeoutMillis = UpdateChecker.TIMEOUT_MS
            socketTimeoutMillis = DOWNLOAD_TIMEOUT_MS
        }
    }
}
