package app.fdroidserver.patching

import app.fdroidserver.LoggingBridge
import app.fdroidserver.apkmirror.ApkMirrorClient
import app.fdroidserver.apkpure.ApkPureClient
import app.fdroidserver.scraper.ScraperClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

private val json = Json { ignoreUnknownKeys = true }

/**
 * On-disk request handed to the `--patch-worker` child process - everything
 * needed to go from a version page URL all the way to a signed, patched APK:
 * resolving + downloading the APK, merging it if it's a split bundle, and
 * running [PatchApplier]. [patchSelection]/[optionOverrides] stand in for an
 * already-loaded `Set<Patch>` (not JSON-serializable) - the worker loads
 * the bundle itself from [patchFile] and hands both maps to [PatchApplier],
 * which turns them into the vendored engine's enabled/disabled name sets and
 * typed option map (see [PatchSelector]).
 */
@Serializable
private data class PatchWorkerRequest(
    /** "APKMIRROR" or "APKPURE" - which client to resolve/download through. */
    val source: String,
    val versionPageUrl: String,
    val flareSolverrUrl: String?,
    /** Stable per-(target, version) path outside [workDir] - if it already
     * exists (a previous job for the same version left it there), download
     * and merge are skipped and this file is patched directly. Callers
     * with multiple patches for the same version pass the same path so the
     * (possibly large) download/merge only happens once. */
    val preparedApkPath: String,
    val patchFile: String,
    val patchSelection: Map<String, Boolean>,
    val optionOverrides: Map<String, Map<String, String>>,
    val packageName: String,
    /** Bypasses the engine's app-version compatibility check - see
     * [PatchApplier.apply]. Defaults to false so a request written by an
     * older build still decodes. */
    val forceCompatibility: Boolean = false,
    /** Whether versions the `.mpp` only supports experimentally count as
     * compatible - see [PatchApplier.apply]. Defaults to false so a request
     * written by an older build still decodes. */
    val includeExperimental: Boolean = false,
    val outputApk: String,
    val workDir: String,
    /** Where this app's published builds are - see [ApkPublisher]. */
    val repoDir: String,
    val targetId: String,
    val recorded: List<PublishedVersionCode.Build>,
    val keystoreFile: String,
    val keystorePassword: String?,
    val keyAlias: String,
    val keyPassword: String,
    val signerName: String,
)

@Serializable
private data class PatchWorkerResponse(
    val success: Boolean,
    val packageName: String? = null,
    val versionName: String? = null,
    /** Names of the patches the engine actually applied - logged by the
     * scheduler so a run's contents are visible without the worker's own
     * stdout. */
    val appliedPatches: List<String> = emptyList(),
    /** The [ApkPublisher.Published] fields; versionCode is null when nothing was signed. */
    val versionCode: Int? = null,
    val newerPublished: String? = null,
    val superseded: List<String> = emptyList(),
    val error: String? = null,
    /** Set (with success = false) when the APK was deliberately not patched
     * because it has no arm64-v8a native code - see [NativeAbiCheck]. Kept
     * apart from [error] so the scheduler can record it as a skip instead of
     * retrying the download every pass. */
    val unsupportedReason: String? = null,
)

/**
 * Runs the *entire* per-version patch job - resolving the download URL,
 * downloading the APK, merging it if it's a split bundle ([BundleMerger]),
 * and patching/signing it ([PatchApplier]) - in a short-lived child JVM
 * instead of the long-running admin-server process. None of the memory-heavy
 * APK work (resource-table parsing during bundle merge, decompile/rewrite/
 * re-sign during patching) should run there, so [PatchScheduler] only ever
 * does version-matching/DB/orchestration work and hands this class a version
 * page URL + patch config - never a downloaded file. Whatever a patch run
 * peaks at is then given back to the OS when the child exits, rather than
 * staying resident in the admin server's heap for the container's lifetime.
 *
 * The two JVMs are sized independently and explicitly. The parent (admin
 * server, or the builder orchestrating a run) is capped small by
 * docker-entrypoint.sh, because it only does DB/matching/orchestration work.
 * This child gets its own, much larger ceiling from `PATCH_WORKER_XMX`
 * (default 1536m) applied below - deliberately passed as a command-line flag
 * rather than inherited through the environment, since an environment-level
 * setting could not differ between parent and child.
 *
 * Request/response cross the process boundary as JSON files under the JVM's
 * temp directory (not the persisted `/srv/fdroid` volume) - simpler than
 * piping stdout and avoids putting the keystore password in a command-line
 * argument (visible in `ps`/`/proc`).
 */
class PatchWorkerLauncher(private val logger: Logger = LoggerFactory.getLogger(PatchWorkerLauncher::class.java.name)) {

    private val javaBin = File(File(System.getProperty("java.home"), "bin"), "java").absolutePath
    private val jarPath = File(PatchWorkerLauncher::class.java.protectionDomain.codeSource.location.toURI()).absolutePath

    /**
     * The child's own heap ceiling. This is the one JVM in the image that
     * genuinely needs room: a YouTube-class patch run (81 patches) peaks
     * around 1.76 GiB resident when given space, so the default here is the
     * figure that leaves headroom without letting a runaway run take the
     * whole container down with it.
     *
     * `-XX:+ExitOnOutOfMemoryError` matters more than the number: without it
     * a heap-exhausted worker can thrash and sit there until the 20-minute
     * timeout below, holding its peak the whole time. With it the child dies
     * immediately and [workerDiedMessage] explains which kind of OOM it was.
     */
    private val workerXmx = System.getenv("PATCH_WORKER_XMX")?.takeIf { it.isNotBlank() } ?: "1536m"

    fun apply(
        source: String,
        versionPageUrl: String,
        flareSolverrUrl: String?,
        preparedApkPath: File,
        patchFile: File,
        patchSelection: Map<String, Boolean>,
        optionOverrides: Map<String, Map<String, String>>,
        packageName: String,
        outputApk: File,
        workDir: File,
        repoDir: File,
        targetId: String,
        recorded: List<PublishedVersionCode.Build>,
        signing: PatchApplier.SigningConfig,
        forceCompatibility: Boolean = false,
        includeExperimental: Boolean = false,
    ): PatchApplier.ApplyResult {
        workDir.mkdirs()
        val requestFile = createRestrictedTempFile("patch-worker-request", ".json")
        val responseFile = createRestrictedTempFile("patch-worker-response", ".json")

        return try {
            requestFile.writeText(
                json.encodeToString(
                    PatchWorkerRequest(
                        source = source,
                        versionPageUrl = versionPageUrl,
                        flareSolverrUrl = flareSolverrUrl,
                        preparedApkPath = preparedApkPath.absolutePath,
                        patchFile = patchFile.absolutePath,
                        patchSelection = patchSelection,
                        optionOverrides = optionOverrides,
                        packageName = packageName,
                        forceCompatibility = forceCompatibility,
                        includeExperimental = includeExperimental,
                        outputApk = outputApk.absolutePath,
                        workDir = workDir.absolutePath,
                        repoDir = repoDir.absolutePath,
                        targetId = targetId,
                        recorded = recorded,
                        keystoreFile = signing.keystoreFile.absolutePath,
                        keystorePassword = signing.keystorePassword,
                        keyAlias = signing.keyAlias,
                        keyPassword = signing.keyPassword,
                        signerName = signing.signerName,
                    ),
                ),
            )

            val process = ProcessBuilder(
                javaBin,
                "-Xmx$workerXmx",
                "-XX:+UseSerialGC",
                "-XX:+ExitOnOutOfMemoryError",
                "-jar", jarPath,
                PATCH_WORKER_FLAG, requestFile.absolutePath, responseFile.absolutePath,
            )
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .start()
            val exited = process.waitFor(20, java.util.concurrent.TimeUnit.MINUTES)
            if (!exited) {
                process.destroyForcibly()
                return PatchApplier.ApplyResult.Failure(null, RuntimeException("patch worker timed out after 20 minutes"))
            }

            // The response file is created empty up front (see
            // createRestrictedTempFile), so "does it exist" says nothing about
            // whether the worker got far enough to write a result - check the
            // content. A worker that dies without writing one leaves this blank,
            // and decoding that raised a JsonDecodingException about an
            // unexpected EOF, which told the operator nothing about what
            // actually happened.
            val responseJson = runCatching { responseFile.readText() }.getOrDefault("")
            if (responseJson.isBlank()) {
                return PatchApplier.ApplyResult.Failure(null, RuntimeException(workerDiedMessage(process.exitValue())))
            }
            val response = json.decodeFromString<PatchWorkerResponse>(responseJson)
            if (response.unsupportedReason != null) {
                PatchApplier.ApplyResult.Unsupported(response.packageName, response.unsupportedReason)
            } else if (response.success) {
                PatchApplier.ApplyResult.Success(
                    response.packageName ?: "",
                    response.versionName ?: "",
                    response.appliedPatches,
                    response.versionCode?.let {
                        ApkPublisher.Published(it, response.newerPublished, response.superseded)
                    },
                )
            } else {
                PatchApplier.ApplyResult.Failure(response.packageName, RuntimeException(response.error ?: "unknown patch worker failure"))
            }
        } catch (e: Exception) {
            logger.error("Failed to run patch worker: $e")
            PatchApplier.ApplyResult.Failure(null, e)
        } finally {
            requestFile.delete()
            responseFile.delete()
        }
    }

    /**
     * Explains a worker that exited without writing a response.
     *
     * Memory is the usual cause and the two shapes look nothing alike in the
     * logs, so they're named explicitly. 137 is SIGKILL, which for a container
     * with a memory limit means the kernel's OOM killer took the worker
     * because the *container* ran out. A plain non-zero exit is usually the
     * JVM itself throwing OutOfMemoryError because its own heap - 25% of what
     * it can see, by default - was too small, which can happen with the
     * container nowhere near its limit.
     */
    private fun workerDiedMessage(exitCode: Int): String = buildString {
        append("patch worker exited with code $exitCode without writing a response")
        when {
            exitCode == 137 || exitCode == 128 + 9 ->
                append(" - killed by SIGKILL, which normally means the container hit its memory limit")
            exitCode != 0 ->
                append(" - check the worker's output above for OutOfMemoryError (the JVM's own heap, not the container limit)")
        }
    }

    private fun createRestrictedTempFile(prefix: String, suffix: String): File {
        val permissions = PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        return Files.createTempFile(prefix, suffix, permissions).toFile()
    }

    companion object {
        const val PATCH_WORKER_FLAG = "--patch-worker"
    }
}

/**
 * Entry point for the child process spawned by [PatchWorkerLauncher] -
 * dispatched to from `Main.kt`'s `main(args)` when invoked as
 * `--patch-worker <requestFile> <responseFile>`. Runs one version's whole
 * download-through-sign job and exits; never touches the admin server,
 * database, or scheduler loops.
 */
object PatchWorkerEntryPoint {
    private val logger = LoggerFactory.getLogger(PatchWorkerEntryPoint::class.java.name)

    fun run(requestPath: String, responsePath: String): Int {
        // Own JVM, so it has to install the bridge itself - this is where the
        // engine and morphe-patcher actually run, and their JUL output is the
        // only per-patch detail there is when a run fails.
        LoggingBridge.install()
        val responseFile = File(responsePath)
        val request = try {
            json.decodeFromString<PatchWorkerRequest>(File(requestPath).readText())
        } catch (e: Exception) {
            logger.error("Failed to read patch worker request: $e")
            return 1
        }

        val response = try {
            runJob(request)
        } catch (e: Exception) {
            logger.error("Patch worker job failed: $e")
            PatchWorkerResponse(false, error = e.toString())
        }

        responseFile.writeText(json.encodeToString(response))
        return if (response.success) 0 else 1
    }

    private fun runJob(request: PatchWorkerRequest): PatchWorkerResponse {
        val workDir = File(request.workDir).apply { mkdirs() }
        val preparedApk = File(request.preparedApkPath)

        if (!preparedApk.exists()) {
            val client: ScraperClient = if (request.source == "APKPURE") {
                ApkPureClient(flareSolverrUrl = request.flareSolverrUrl)
            } else {
                ApkMirrorClient(flareSolverrUrl = request.flareSolverrUrl)
            }

            val downloadInfo = client.resolveDownloadUrl(request.versionPageUrl)
                ?: return PatchWorkerResponse(false, error = "failed to resolve download URL for ${request.versionPageUrl}")

            val rawFile = File(workDir, "download.bin")
            if (!client.downloadApk(downloadInfo.url, rawFile, downloadInfo.referer)) {
                return PatchWorkerResponse(false, error = "failed to download ${request.versionPageUrl}")
            }

            // Bundle merging (.apkm/.xapk splits -> one APK) loads every
            // split's resource table into memory via reandroid and is just as
            // memory-spiky as patching itself - this is exactly why it (like
            // the download above) runs here, in the unbounded-heap worker,
            // rather than in PatchScheduler's admin-server process.
            //
            // Built under a temporary name and moved into place only once
            // complete: preparedApk is reused by later jobs for the same
            // version, so a worker killed mid-merge (OOM, timeout) must not
            // leave a truncated file under that name for them to patch.
            val bundleMerger = BundleMerger()
            val partial = File(workDir, "prepared.apk.part")
            if (bundleMerger.isBundle(rawFile)) {
                bundleMerger.merge(rawFile, partial)
                rawFile.delete()
            } else {
                Files.move(rawFile.toPath(), partial.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            preparedApk.parentFile?.mkdirs()
            Files.move(partial.toPath(), preparedApk.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        // Checked on every run, not only after a fresh download, so an APK
        // prepared before this check existed can't slip through.
        val abiCheck = NativeAbiCheck.check(preparedApk)
        if (abiCheck is NativeAbiCheck.Result.Unsupported) {
            logger.warn("Not patching ${request.versionPageUrl}: ${abiCheck.reason}")
            return PatchWorkerResponse(false, request.packageName, unsupportedReason = abiCheck.reason)
        }

        val applier = PatchApplier()
        // Patch filtering (defaults, package + app-version compatibility) and
        // option typing now happen inside PatchApplier/the engine, so the whole
        // loaded bundle is handed over as-is rather than pre-filtered here.
        val loadedPatches = applier.loadPatches(File(request.patchFile))
        val signing = PatchApplier.SigningConfig(
            keystoreFile = File(request.keystoreFile),
            keystorePassword = request.keystorePassword,
            keyAlias = request.keyAlias,
            keyPassword = request.keyPassword,
            signerName = request.signerName,
        )
        return when (
            val result = applier.apply(
                inputApk = preparedApk,
                patches = loadedPatches,
                selection = request.patchSelection,
                optionOverrides = request.optionOverrides,
                packageName = request.packageName,
                outputApk = File(request.outputApk),
                workDir = workDir,
                repoDir = File(request.repoDir),
                targetId = request.targetId,
                recorded = request.recorded,
                signing = signing,
                forceCompatibility = request.forceCompatibility,
                includeExperimental = request.includeExperimental,
            )
        ) {
            is PatchApplier.ApplyResult.Success ->
                PatchWorkerResponse(
                    true, result.packageName, result.versionName, result.appliedPatches,
                    versionCode = result.published?.versionCode,
                    newerPublished = result.published?.newerPublished,
                    superseded = result.published?.superseded.orEmpty(),
                )
            is PatchApplier.ApplyResult.Failure -> PatchWorkerResponse(false, result.packageName, error = result.error.toString())
            is PatchApplier.ApplyResult.Unsupported ->
                PatchWorkerResponse(false, result.packageName, unsupportedReason = result.reason)
        }
    }
}
