package app.fdroidserver.patching

import app.morphe.engine.PatchEngine
import app.morphe.engine.PatchEvent
import app.morphe.engine.patches.PatchBundleLoader
import app.morphe.patcher.patch.Patch
import kotlinx.coroutines.runBlocking
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Thin adapter between this server's config shapes and
 * [app.morphe.engine.PatchEngine] - the patching pipeline vendored from
 * morphe-desktop (see `app/morphe/engine/README.md`). Patch filtering,
 * applying and rebuilding happen in the engine (signing is [ApkPublisher]'s,
 * which has to set the version code first), so this server patches exactly the way the official
 * desktop app does; this class only translates our
 * `patch_selection`/`option_overrides` maps into a [PatchEngine.Config] and
 * the engine's [PatchEngine.Result] back into an [ApplyResult].
 *
 * Replaces the hand-rolled `Patcher`/`PatcherConfig`/`ApkUtils` pipeline this
 * file used to carry. Behaviour inherited from the engine that the old
 * pipeline didn't have:
 *  - version-scoped compatibility filtering (a patch that declares support
 *    for specific app versions is skipped for other versions - see
 *    [forceCompatibility] for the escape hatch)
 *  - split-bundle (`.apkm`/`.xapk`/`.apks`) merging as step 0 (this server
 *    normally pre-merges in [PatchWorkerEntryPoint], so it's a no-op here)
 *  - options set through morphe-patcher's own `setOptions`, which reports
 *    unknown keys and bad values instead of throwing
 */
class PatchApplier(private val logger: Logger = LoggerFactory.getLogger(PatchApplier::class.java.name)) {

    data class SigningConfig(
        val keystoreFile: File,
        val keystorePassword: String? = null,
        val keyAlias: String = "morphe-fdroid-server",
        val keyPassword: String = "morphe-fdroid-server",
        val signerName: String = "morphe-fdroid-server",
    )

    sealed class ApplyResult {
        /** [appliedPatches] is what actually landed in the output APK - with
         * strict failure handling (see [apply]) this is every selected patch. */
        data class Success(
            val packageName: String,
            val versionName: String,
            val appliedPatches: List<String> = emptyList(),
            val published: ApkPublisher.Published? = null,
        ) : ApplyResult()

        data class Failure(val packageName: String?, val error: Throwable) : ApplyResult()

        /** The APK was not patched because devices served by this repo can't
         * run it (see [NativeAbiCheck]); [reason] is shown in the admin UI. */
        data class Unsupported(val packageName: String?, val reason: String) : ApplyResult()
    }

    /** Loads every patch out of [patchFile] through the engine's
     * [PatchBundleLoader], which isolates per-bundle load failures and keeps
     * the file each patch came from. */
    fun loadPatches(patchFile: File): Set<Patch> = PatchBundleLoader.loadFlat(setOf(patchFile))

    /**
     * Applies the enabled subset of [patches] to [inputApk], producing a
     * signed APK at [outputApk]. [workDir] is the engine's scratch space and
     * should be unique per invocation (the caller cleans it up). [repoDir]
     * holds the builds already published, which [ApkPublisher] orders this
     * one of [targetId] against, together with the [recorded] ones.
     *
     * [selection] is our `patch_selection` map (patch name -> on/off); names
     * absent from it keep the patch's own `default` flag. [optionOverrides]
     * is `option_overrides` (patch name -> option key -> value as a string
     * from the admin UI), converted to the options' real types by
     * [PatchSelector.convertOptions].
     *
     * [forceCompatibility] patches [packageName] even at a version no
     * selected patch lists - set it when an operator pinned this exact app
     * version by hand; leave it off when the version list was derived from
     * the `.mpp` itself. If some selected patches do list the version, only
     * the ones that support it run (see [supportsForcedVersion]).
     *
     * Otherwise a patch runs only on versions its `.mpp` declares for
     * [packageName] (see [supportsAppVersion]); [includeExperimental] also
     * accepts the ones declared experimental, including an experimental
     * "any version" target - the attachment's "include experimental
     * versions" opt-in, which picked the version in the first place.
     *
     * Failure handling is strict: if any selected patch throws, no APK is
     * written and this returns [ApplyResult.Failure]. A partially patched
     * build published to an F-Droid repo unattended would be worse than no
     * build at all, so the engine's lenient `failOnError = false` mode is
     * deliberately not used here.
     */
    fun apply(
        inputApk: File,
        patches: Set<Patch>,
        selection: Map<String, Boolean>,
        optionOverrides: Map<String, Map<String, String>>,
        packageName: String,
        outputApk: File,
        workDir: File,
        repoDir: File,
        targetId: String,
        recorded: List<PublishedVersionCode.Build>,
        signing: SigningConfig,
        forceCompatibility: Boolean = false,
        includeExperimental: Boolean = false,
    ): ApplyResult {
        workDir.mkdirs()
        val unsignedApk = File(workDir, "patched-unsigned.apk")

        val (enabled, disabled) = PatchSelector.splitSelection(selection)
        val selected = patches.filter { patch -> patch.name?.let { selection[it] ?: patch.default } ?: false }
        val config = PatchEngine.Config(
            inputApk = inputApk,
            patches = patches,
            outputApk = unsignedApk,
            enabledPatches = enabled,
            disabledPatches = disabled,
            // The engine's own forceCompatibility stays off: it would run
            // every patch regardless of what this filter says.
            versionFilter = { patch, pkg, versionName ->
                if (forceCompatibility) {
                    patch.supportsForcedVersion(selected, pkg, versionName)
                } else {
                    patch.supportsAppVersion(pkg, versionName, includeExperimental)
                }
            },
            patchOptions = PatchSelector.convertOptions(patches, optionOverrides),
            // Signed by ApkPublisher, once the version code is set.
            unsigned = true,
            tempDir = workDir,
            // The engine's own patch history (a JSON store under its data
            // directory, plus a SHA-256 of every output APK) duplicates what
            // this server already keeps in SQLite, and nothing here reads it.
            recordHistory = false,
        )

        val result = try {
            runBlocking {
                // The engine reports facts rather than progress text now, and
                // writes every PatchEvent.Log to its own Logger before handing
                // it over - which LoggingBridge already routes into logback, so
                // logging them again here would double every line. The step
                // transitions are what that stream doesn't carry on its own.
                PatchEngine.patch(config) { event ->
                    if (event is PatchEvent.StepStarted) logger.info("Step: {}", event.step.name.lowercase())
                }
            }
        } catch (e: Exception) {
            // The engine only throws for init errors (e.g. the APK can't be
            // opened at all); every pipeline step failure comes back as a
            // Result with success = false.
            return ApplyResult.Failure(null, e)
        }

        if (!result.success) {
            return ApplyResult.Failure(result.packageName, RuntimeException(failureSummary(result)))
        }
        if (packageName.isNotBlank() && result.packageName != packageName) {
            // Caught here as well as in PatchScheduler so a mismatch can never
            // reach the repo directory, whichever entry point ran the job.
            return ApplyResult.Failure(
                result.packageName,
                RuntimeException("patched APK is ${result.packageName}, expected $packageName"),
            )
        }
        // Nothing applied: the scheduler discards it, so don't sign the stock app.
        if (result.appliedPatches.isEmpty()) return ApplyResult.Success(result.packageName, result.packageVersion)

        val published = try {
            ApkPublisher.publish(unsignedApk, outputApk, repoDir, targetId, recorded, signing)
        } catch (e: Exception) {
            return ApplyResult.Failure(result.packageName, RuntimeException("signing failed: ${e.message}", e))
        }
        return ApplyResult.Success(result.packageName, result.packageVersion, result.appliedPatches, published)
    }

    /** Flattens the engine's per-step / per-patch failure detail into one
     * message, since [ApplyResult.Failure] carries a single throwable that
     * ends up in the logs and the admin UI. */
    private fun failureSummary(result: PatchEngine.Result): String {
        val failedStep = result.stepResults.firstOrNull { !it.success }
        val stepPart = failedStep?.let { "${it.step.name.lowercase()} failed: ${it.error ?: "unknown error"}" }
            ?: "patching failed"
        if (result.failedPatches.isEmpty()) return stepPart
        // Patch errors are full stack traces (the engine records them that
        // way); only the first line of each is useful in a one-line summary.
        val patchPart = result.failedPatches.joinToString("; ") { failed ->
            "${failed.name}: ${failed.error.lineSequence().firstOrNull()?.trim().orEmpty()}"
        }
        return "$stepPart (failed patches: $patchPart)"
    }
}
