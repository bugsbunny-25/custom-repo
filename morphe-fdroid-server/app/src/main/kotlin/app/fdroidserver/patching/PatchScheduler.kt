package app.fdroidserver.patching

import app.fdroidserver.apkmirror.ApkMirrorClient
import app.fdroidserver.apkpure.ApkPureClient
import app.fdroidserver.config.AppConfig
import app.fdroidserver.fdroidrepo.FdroidRepoManager
import app.fdroidserver.scraper.ScraperClient
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Orchestrates the whole patching pipeline: for each enabled patch target
 * (an app), check APKMirror for a new version matching one of its attached
 * library patches - falling back to APKPure for versions APKMirror doesn't
 * list, when the target has an APKPure URL configured - then hand the
 * version page URL + patch config off to [PatchWorkerLauncher], which
 * downloads, merges (if it's a bundle), patches, and signs the APK in a
 * separate short-lived JVM, and publish the result into the patched F-Droid
 * repo - keeping only the newest 3 versions per (app, patch) pair. This class
 * itself never downloads or opens an APK - only version-list scraping
 * (`apkMirrorClient.getVersions`/`apkPureClient.getVersions`, lightweight
 * HTML parsing) and DB/orchestration work run in the admin-server process.
 *
 * Direct Kotlin port of the orchestration in the old Python
 * `patch_checker.py`'s `check_for_updates()`. The output filename no longer
 * carries a `{lang}-{dpi}-{arch}` variant suffix the Python version had:
 * that was tied to Python's manual split-selection logic in `apk_bundle.py`,
 * which [BundleMerger] replaces with morphe-patcher's `ApkMerger` - which
 * merges every split unconditionally (see `BundleMerger`'s doc comment), so
 * there's no longer a single "selected variant" to name the file after.
 */
class PatchScheduler(
    private val appConfig: AppConfig,
    private val apkMirrorClient: ApkMirrorClient,
    private val apkPureClient: ApkPureClient,
    private val patchLibrary: PatchLibrary,
    private val patchWorkerLauncher: PatchWorkerLauncher,
    private val patchesDir: File,
    private val patchedRepoDir: File,
    private val tmpDir: File,
    private val fdroidRepoManager: FdroidRepoManager,
    private val signing: PatchApplier.SigningConfig,
    private val schema: AppConfig.PatchSchema = AppConfig.PatchSchemas.Mobile,
    private val logger: Logger = LoggerFactory.getLogger(PatchScheduler::class.java.name),
) {
    /** Set by [refreshFlareSolverrUrl] and handed to each worker request -
     * the worker builds its own [ApkMirrorClient]/[ApkPureClient] instances
     * in a fresh process, so it can't share this process's client objects. */
    private var flareSolverrUrl: String? = null

    /** When each (target, patch, app version, bundle version) last failed to
     * patch - see [FAILED_RETRY_INTERVAL]. In memory only: a restart retries. */
    private val recentFailures = java.util.concurrent.ConcurrentHashMap<String, Instant>()

    private fun failureKey(targetId: String, patchId: String, version: String, bundleVersion: String) =
        "$targetId::$patchId::$version::$bundleVersion"

    /** File names of the builds made since the last [publishUpdates], which
     * must not be cleaned up before they were ever listed. */
    private val unlistedBuilds = mutableSetOf<String>()

    /** Serializes every run of this scheduler: the background loop, "Patch
     * now", "Patch all" and "Patch specific version" otherwise ran side by
     * side, patching the same target twice and deleting each other's
     * prepared APK out from under the worker. */
    private val runLock = Mutex()

    suspend fun checkForUpdates(): Boolean = runLock.withLock {
        refreshFlareSolverrUrl()
        val library = appConfig.patchLibraryById(schema)
        val targets = appConfig.listEnabledPatchTargets(schema)

        var anyUpdated = false
        for (target in targets) {
            if (checkEnabledTarget(target, library)) anyUpdated = true
        }

        // A build is recorded as done when its APK is in the repo, so an index
        // run that failed after that has to be made up for here: nothing else
        // would list the build until the app is patched again.
        if (anyUpdated || fdroidRepoManager.isIndexStale(patchedRepoDir)) publishUpdates()
        logger.info("Patch update check completed")
        anyUpdated
    }

    /** Pulls the current FlareSolverr URL out of Settings and hands it to
     * [apkMirrorClient] - it's stored/edited in the DB via the admin UI's
     * Settings page rather than a Docker env var, so re-reading it at the
     * start of each entry point (rather than once at startup) is what lets a
     * value changed in Settings take effect on the very next run.
     * [ApkMirrorClient.flareSolverrUrl]'s own setter discards anything that
     * doesn't look like a usable http(s) URL, so a blank/malformed setting
     * just disables the fallback rather than misbehaving. */
    private suspend fun refreshFlareSolverrUrl() {
        val url = appConfig.getSettings().flareSolverrUrl
        apkMirrorClient.flareSolverrUrl = url
        apkPureClient.flareSolverrUrl = url
        flareSolverrUrl = url
    }

    /** Which source a candidate version (and its download page) came from, so
     * the patch worker resolves/downloads it through the right client. */
    private enum class Source { APKMIRROR, APKPURE }

    /** APKPure download/app URLs live under apkpure.com (and its download
     * CDNs); anything else is treated as APKMirror. Used by
     * [runSpecificVersion] to route a user-pasted version URL to the right
     * client. */
    private fun sourceForUrl(url: String): Source =
        if (Regex("""apkpure\.""", RegexOption.IGNORE_CASE).containsMatchIn(url)) Source.APKPURE else Source.APKMIRROR

    /** Runs the patching pipeline for a single enabled target, identified by
     * [targetId] - used by the admin UI's "Patch now" button, as opposed to
     * [checkForUpdates]'s scheduled sweep over every enabled target. Returns
     * whether a new patched version was published. */
    suspend fun runTargetNow(targetId: String): Boolean = runLock.withLock {
        refreshFlareSolverrUrl()
        val library = appConfig.patchLibraryById(schema)
        val target = appConfig.listEnabledPatchTargets(schema).firstOrNull { it.id == targetId }
        if (target == null) {
            logger.warn("$targetId: not found or not enabled, skipping manual patch run")
            return@withLock false
        }

        // A manual run retries a recent failure straight away - the operator
        // is presumably clicking because they fixed something.
        val updated = checkEnabledTarget(target, library, retryRecentFailures = true)
        if (updated) publishUpdates()
        updated
    }

    /** Patches a single [target] at a user-specified [versionPageUrl] and
     * [version] with every patch attached to it, bypassing the normal
     * version-listing and `supported_versions` matching in [checkTarget]
     * entirely - the admin UI's "Patch specific version" button uses this
     * when the user pastes a version-specific APKMirror page instead of
     * waiting for the target's own app-listing page to surface it. [version]
     * is taken as user input rather than scraped off the page, since
     * APKMirror version strings don't reliably follow a single numeric
     * pattern (dates, build hashes, "beta"/"rc" suffixes, etc.) that a regex
     * could extract for every app. [versionPageUrl] may be an APKMirror
     * version page or an APKPure `/download/{version}` page - the source is
     * detected from the URL host so either works. Returns whether anything was
     * published. */
    suspend fun runSpecificVersion(targetId: String, version: String, versionPageUrl: String): Boolean = runLock.withLock {
        refreshFlareSolverrUrl()
        val library = appConfig.patchLibraryById(schema)
        val target = appConfig.listEnabledPatchTargets(schema).firstOrNull { it.id == targetId }
        if (target == null) {
            logger.warn("$targetId: not found or not enabled, skipping specific-version patch run")
            return@withLock false
        }
        if (target.patches.isEmpty()) {
            logger.info("${target.id}: no patches attached, skipping specific-version patch run")
            return@withLock false
        }

        val source = sourceForUrl(versionPageUrl)
        val preparedApkPath = preparedApkPathFor(target.id, version)

        var updated = false
        try {
            for (attachment in target.patches) {
                val libEntry = library[attachment.patchId]
                if (libEntry == null) {
                    logger.warn("${target.id}: attached patch '${attachment.patchId}' not found in library, skipping")
                    continue
                }
                // The operator pasted this exact version page, so honour it even
                // if the .mpp doesn't list the version - see applyPatchToVersion's
                // forceCompatibility parameter.
                if (
                    applyPatchToVersion(
                        target, attachment, libEntry, version, versionPageUrl, source, preparedApkPath,
                        forceCompatibility = true,
                    )
                ) {
                    updated = true
                }
            }
        } finally {
            preparedApkPath.delete()
        }

        if (updated) publishUpdates()
        updated
    }

    /** Per-(target, version) path for the downloaded/merged APK, shared by
     * every attachment patched at that version in one run. Prefixed with the
     * repo directory's name because the phone and TV schedulers share
     * [tmpDir] and run at the same time, and target ids are only unique
     * within one of them. */
    private fun preparedApkPathFor(targetId: String, version: String): File =
        File(tmpDir, "${patchedRepoDir.name}-$targetId-${fileSafe(version)}-prepared.apk")

    /** Cleans up first, so the index never lists an APK that is then deleted. */
    private suspend fun publishUpdates() {
        val current = appConfig.listEnabledPatchTargets(schema).flatMap { target ->
            recordsByPatch(target.id).values.mapNotNull { PatchUpdatePolicy.latestPublished(it)?.output }
        }
        fdroidRepoManager.pruneOldVersions(
            File(patchedRepoDir, "repo"), MAX_VERSIONS_PER_APP,
            // Same ordering as the update policy: plain dot-splitting ranked
            // "26.5.1+rc1-..." and "26.5.2+rc1-..." as equal, so the newest
            // build could be the one deleted. Unorderable ones fall back to
            // file age.
            versionOrder = { a, b ->
                VersionOrder.compare(versionOf(a), versionOf(b)) ?: a.lastModified().compareTo(b.lastModified())
            },
            keepAlways = unlistedBuilds + current,
        ) { file ->
            // Filenames are {targetId}__{patchId}__{version}.apk - group by the
            // (targetId, patchId) prefix so cleanup is independent per version.
            file.nameWithoutExtension.split("__").take(2).joinToString("__")
        }
        unlistedBuilds.clear()
        if (!fdroidRepoManager.updateIndex(patchedRepoDir)) {
            logger.error("The index of $patchedRepoDir was not updated, so new builds are not offered yet - the next check tries again")
        }
    }

    private suspend fun recordsByPatch(targetId: String): Map<String, List<PatchUpdatePolicy.Record>> =
        appConfig.patchCheckedEntries(schema, targetId)
            .groupBy({ it.patchId }, { PatchUpdatePolicy.Record(it.version, it.patchVersion, it.output) })

    private fun versionOf(apk: File): String = apk.nameWithoutExtension.substringAfterLast("__")

    private suspend fun checkEnabledTarget(
        target: AppConfig.EnabledPatchTarget,
        library: Map<String, AppConfig.PatchLibraryEntry>,
        retryRecentFailures: Boolean = false,
    ): Boolean {
        if (target.apkmirrorUrl.isBlank()) {
            logger.warn("${target.id}: no apkmirror_url configured, skipping")
            return false
        }
        if (target.patches.isEmpty()) {
            logger.info("${target.id}: no patches attached, skipping")
            return false
        }

        // An APKMirror failure (a Cloudflare challenge, usually) no longer
        // ends the check: the APKPure fallback, when configured, is exactly
        // for versions APKMirror can't give us.
        val versions = try {
            apkMirrorClient.getVersions(target.apkmirrorUrl)
        } catch (e: Exception) {
            logger.error("${target.id}: error fetching apkmirror versions: $e")
            if (target.apkpureUrl.isBlank()) return false
            emptyList()
        }

        return checkTarget(target, library, versions, retryRecentFailures)
    }

    /** A candidate version paired with the source that will resolve/download
     * it (in the patch worker - see [applyPatchToVersion]). */
    private data class SourcedCandidate(val entry: ScraperClient.VersionEntry, val source: Source)

    private suspend fun checkTarget(
        target: AppConfig.EnabledPatchTarget,
        library: Map<String, AppConfig.PatchLibraryEntry>,
        apkmirrorVersions: List<ScraperClient.VersionEntry>,
        retryRecentFailures: Boolean,
    ): Boolean {
        var updated = false
        // Stable per-version prepared-APK paths so multiple patch attachments
        // matching the same version share one download+merge (done by the
        // first worker invocation for that version; later ones for the same
        // version see the file already exists and skip straight to patching -
        // see PatchWorkerEntryPoint.runJob). Cleaned up once per checkTarget
        // call, same lifetime the old downloaded-file cache had.
        val preparedApkPaths = mutableSetOf<File>()

        // APKPure is a fallback: only fetched (once, memoized) when APKMirror
        // doesn't list a version an attachment needs, and only if the target
        // actually has an APKPure URL configured. A fetch failure logs and
        // yields an empty list rather than sinking the whole target - APKMirror
        // is still the primary source.
        var apkpureFetched = false
        var apkpureVersionsCache: List<ScraperClient.VersionEntry> = emptyList()
        fun apkpureVersions(): List<ScraperClient.VersionEntry> {
            if (target.apkpureUrl.isBlank()) return emptyList()
            if (!apkpureFetched) {
                apkpureFetched = true
                apkpureVersionsCache = try {
                    apkPureClient.getVersions(target.apkpureUrl)
                } catch (e: Exception) {
                    logger.error("${target.id}: error fetching apkpure versions: $e")
                    emptyList()
                }
            }
            return apkpureVersionsCache
        }

        try {
            for (attachment in target.patches) {
                val libEntry = library[attachment.patchId]
                if (libEntry == null) {
                    logger.warn("${target.id}: attached patch '${attachment.patchId}' not found in library, skipping")
                    continue
                }

                // What's already been done for this attachment: the newest
                // published (app version, bundle version) combo, plus
                // skipped markers - see PatchUpdatePolicy.
                val records = PatchUpdatePolicy.rebuildIfMissing(
                    recordsByPatch(target.id)[attachment.patchId].orEmpty(),
                ) { File(patchedRepoDir, "repo/$it").isFile }
                val stored = PatchUpdatePolicy.latestPublished(records)

                // An explicit operator override (attachment.supportedVersions,
                // set via the admin UI) pins exact versions; otherwise the
                // list comes from the .mpp's own declared compatibility, which
                // is the patch author's "known to work with" list and can
                // include many old historical versions.
                val usingDerivedVersions = attachment.supportedVersions.isEmpty()
                val derived = if (usingDerivedVersions) {
                    deriveSupportedVersions(libEntry, target.packageName, attachment.patchSelection)
                } else {
                    null
                }
                val listedVersions = attachment.supportedVersions.ifEmpty {
                    derived?.let { AppVersionSupport.mergedPatchableVersions(it, attachment.includeExperimentalVersions) }.orEmpty()
                }
                // The published version can be one the bundle only supports
                // experimentally, with the opt-in off: it was turned off, or
                // the bundle changed its mind. No older version is offered in
                // its place, so it keeps getting new bundle versions.
                val keepsExperimental = stored != null && derived != null &&
                    !matchesSupportedVersion(stored.version, listedVersions) &&
                    matchesSupportedVersion(
                        stored.version, AppVersionSupport.mergedPatchableVersions(derived, includeExperimental = true),
                    )
                val supportedVersions = if (keepsExperimental) listedVersions + stored.version else listedVersions
                if (supportedVersions.isEmpty()) {
                    if (derived != null && AppVersionSupport.mergedPatchableVersions(derived, includeExperimental = true).isNotEmpty()) {
                        logger.warn(
                            "${target.id}: the .mpp for patch '${attachment.patchId}' only declares experimental " +
                                "versions of ${target.packageName}, and the attachment doesn't include experimental versions, skipping",
                        )
                    } else {
                        logger.warn("${target.id}: no supported_versions configured for patch '${attachment.patchId}' and none found in the .mpp file, skipping")
                    }
                    continue
                }

                // Picks the highest listed version the policy allows (newer
                // than the stored combo's app version, or the same one with a
                // newer bundle) - not the first one in listing order, since
                // APKMirror's feed is ordered by publish time.
                fun pick(list: List<ScraperClient.VersionEntry>): ScraperClient.VersionEntry? {
                    val matching = list.filter { matchesSupportedVersion(it.version, supportedVersions) }
                    val chosen = PatchUpdatePolicy.selectVersion(
                        matching.map { it.version }, records, libEntry.version, pinned = !usingDerivedVersions,
                    ) ?: return null
                    return matching.first { it.version == chosen }
                }

                val fromFeed = pick(apkmirrorVersions)?.let { SourcedCandidate(it, Source.APKMIRROR) }

                // The feed only holds the newest ~10 releases, and the version
                // a bundle supports is often older than that, as is the stored
                // one by the time a new bundle comes out. So anything better
                // than the feed's pick is looked up directly: on its APKMirror
                // release page, then in APKPure's list.
                val unavailable = mutableListOf<String>()
                fun findOffFeed(): SourcedCandidate? {
                    val wanted = supportedVersions.filter { '*' !in it && '?' !in it }.toMutableSet()
                    stored?.version?.takeIf { matchesSupportedVersion(it, supportedVersions) }?.let { wanted += it }
                    wanted -= apkmirrorVersions.map { it.version }.toSet()
                    repeat(MAX_OFF_FEED_LOOKUPS) {
                        val version = PatchUpdatePolicy.selectVersion(
                            wanted.toList(), records, libEntry.version, pinned = !usingDerivedVersions,
                        ) ?: return null
                        if (fromFeed != null && !PatchUpdatePolicy.isNewer(version, fromFeed.entry.version)) return null
                        apkMirrorClient.findReleasePage(apkmirrorVersions, version)
                            ?.let { return SourcedCandidate(it, Source.APKMIRROR) }
                        apkpureVersions().firstOrNull { it.version == version }
                            ?.let { return SourcedCandidate(it, Source.APKPURE) }
                        unavailable += version
                        wanted -= version
                    }
                    return null
                }

                val listedCandidate = findOffFeed() ?: fromFeed
                    ?: pick(apkpureVersions())?.let { SourcedCandidate(it, Source.APKPURE) }

                unavailable.forEach { version ->
                    val alsoApkpure = if (target.apkpureUrl.isNotBlank()) " or apkpure" else ""
                    logger.warn(
                        "${target.id}: version $version supported by patch '${attachment.patchId}' " +
                            "not found on apkmirror$alsoApkpure, skipping",
                    )
                }
                if (listedCandidate == null && stored != null) {
                    val behind = PatchUpdatePolicy.bundleMovedUp(libEntry.version, stored.patchVersion)
                    if (behind) {
                        logger.warn(
                            "${target.id}: published ${stored.version} was not patched again with " +
                                "'${attachment.patchId}' ${libEntry.version}: the bundle doesn't support it, or no source has it",
                        )
                    } else {
                        logger.info(
                            "${target.id}: '${attachment.patchId}' is up to date " +
                                "(app ${stored.version}, patches ${stored.patchVersion})",
                        )
                    }
                }

                val candidate = listedCandidate ?: continue

                val version = candidate.entry.version
                val failureKey = failureKey(target.id, attachment.patchId, version, libEntry.version)
                val failedAt = recentFailures[failureKey]
                if (!retryRecentFailures && failedAt != null && Duration.between(failedAt, Instant.now()) < FAILED_RETRY_INTERVAL) {
                    logger.info(
                        "${target.id}: $version with '${attachment.patchId}' ${libEntry.version} failed at $failedAt, " +
                            "not retrying before ${failedAt.plus(FAILED_RETRY_INTERVAL)}",
                    )
                    continue
                }
                logger.info(
                    "${target.id}: patching $version with '${attachment.patchId}' ${libEntry.version} " +
                        "(source: ${candidate.source.name.lowercase()})",
                )

                val preparedApkPath = preparedApkPathFor(target.id, version)
                preparedApkPaths += preparedApkPath

                if (
                    applyPatchToVersion(
                        target, attachment, libEntry, version,
                        candidate.entry.pageUrl, candidate.source, preparedApkPath,
                        // Versions the operator pinned by hand win over the .mpp's
                        // own compatibility list; a derived list came from that same
                        // .mpp, so the engine's check (which honours the attachment's
                        // experimental opt-in too) agrees with it.
                        forceCompatibility = !usingDerivedVersions,
                        includeExperimental = attachment.includeExperimentalVersions ||
                            (keepsExperimental && version == stored?.version),
                    )
                ) {
                    updated = true
                }
            }
        } finally {
            preparedApkPaths.forEach { it.delete() }
        }

        return updated
    }

    /** Resolves, downloads, merges (if needed), patches, and signs [version]
     * of [target] for one attached patch - entirely inside the patch
     * worker's separate JVM (see [PatchWorkerLauncher]) - then records the
     * result and returns whether it was published. Shared by [checkTarget]'s
     * per-version sweep and [runSpecificVersion]'s direct, user-triggered
     * single-version run; both pass a [preparedApkPath] that's shared across
     * every attachment for the same [version] so the download/merge only
     * happens once (see the worker's own existence check).
     *
     * [forceCompatibility] is handed through to [PatchApplier.apply]: it
     * allows a version that no selected patch lists, where the patches would
     * otherwise all be skipped. Pass it when the version being patched was
     * chosen by an operator (a pinned `supported_versions` entry, or a pasted
     * version page) rather than derived from the `.mpp`'s compatibility list -
     * they asked for that version specifically. */
    private suspend fun applyPatchToVersion(
        target: AppConfig.EnabledPatchTarget,
        attachment: AppConfig.PatchAttachmentView,
        libEntry: AppConfig.PatchLibraryEntry,
        version: String,
        versionPageUrl: String,
        source: Source,
        preparedApkPath: File,
        forceCompatibility: Boolean,
        includeExperimental: Boolean = attachment.includeExperimentalVersions,
    ): Boolean {
        val patchFile = File(patchesDir, libEntry.file)
        if (!patchFile.exists()) {
            logger.error("${target.id}: patch file missing: $patchFile")
            return false
        }

        val outputName = "${target.id}__${attachment.patchId}__${fileSafe(version)}.apk"
        val outputPath = File(patchedRepoDir, "repo/$outputName")
        outputPath.parentFile?.mkdirs()
        val cacheKey = "$version::${attachment.patchId}"

        val workDir = File(tmpDir, "patch-${patchedRepoDir.name}-${target.id}-${attachment.patchId}-${System.currentTimeMillis()}")
        // The worker writes here, and the APK only replaces whatever is in
        // the repo once it's been checked below. Re-patching a version with a
        // newer bundle overwrites the published file, so a failed or
        // mismatched run must never touch it: before, the engine copied its
        // output straight into the repo and a package-mismatch failure left
        // the wrong APK there to be indexed.
        val stagedOutput = File(tmpDir, "staged-${patchedRepoDir.name}-${System.currentTimeMillis()}-$outputName")

        val recorded = appConfig.patchCheckedEntries(schema, target.id).mapNotNull { entry ->
            entry.versionCode?.let { PublishedVersionCode.Build(entry.output, entry.version, it.toLong()) }
        }

        val result = try {
            patchWorkerLauncher.apply(
                source.name,
                versionPageUrl,
                flareSolverrUrl,
                preparedApkPath,
                patchFile,
                attachment.patchSelection,
                attachment.optionOverrides,
                target.packageName,
                stagedOutput,
                workDir,
                File(patchedRepoDir, "repo"),
                target.id,
                recorded,
                signing,
                forceCompatibility,
                includeExperimental,
            )
        } finally {
            workDir.deleteRecursively()
        }

        try {
            return handleResult(result, target, attachment, libEntry, version, stagedOutput, outputPath, outputName, cacheKey)
        } finally {
            stagedOutput.delete()
        }
    }

    private suspend fun handleResult(
        result: PatchApplier.ApplyResult,
        target: AppConfig.EnabledPatchTarget,
        attachment: AppConfig.PatchAttachmentView,
        libEntry: AppConfig.PatchLibraryEntry,
        version: String,
        stagedOutput: File,
        outputPath: File,
        outputName: String,
        cacheKey: String,
    ): Boolean {

        return when (result) {
            is PatchApplier.ApplyResult.Success -> {
                val failureKey = failureKey(target.id, attachment.patchId, version, libEntry.version)
                if (target.packageName.isNotBlank() && result.packageName != target.packageName) {
                    logger.error("${target.id}: package mismatch for $version (expected ${target.packageName}, got ${result.packageName}), discarding")
                    recentFailures[failureKey] = Instant.now()
                    return false
                }
                // Every selected patch skipped itself (e.g. none supports this
                // app version) - the "patched" APK would just be the stock app
                // re-signed, which is worse than publishing nothing.
                if (result.appliedPatches.isEmpty()) {
                    logger.error("${target.id}: no patches from '${attachment.patchId}' applied to $version, discarding")
                    recentFailures[failureKey] = Instant.now()
                    return false
                }
                if (result.versionName.isNotBlank() && result.versionName != version) {
                    logger.warn(
                        "${target.id}: downloaded APK reports version ${result.versionName}, " +
                            "listed as $version - recording it under the listed version",
                    )
                }
                if (!stagedOutput.isFile || stagedOutput.length() == 0L) {
                    logger.error("${target.id}: patch worker reported success for $version but wrote no APK")
                    recentFailures[failureKey] = Instant.now()
                    return false
                }
                moveIntoRepo(stagedOutput, outputPath)
                unlistedBuilds += outputName
                // `fdroid update` archives builds it can't list; a copy of
                // this one left there is obsolete now.
                File(patchedRepoDir, "archive/$outputName").delete()
                logger.info(
                    "${target.id}: patched $version with '${attachment.patchId}' ${libEntry.version} " +
                        "(${result.appliedPatches.size} patches applied, version code ${result.published?.versionCode})",
                )
                result.published?.newerPublished?.let { newer ->
                    logger.warn(
                        "${target.id}: $version is not offered as an update, because the newer app version $newer " +
                            "is published too - devices have to uninstall the app to move back to $version",
                    )
                }
                result.published?.superseded.orEmpty().filter { it != outputName }.forEach { old ->
                    logger.warn(
                        "${target.id}: removing $old, which has the highest version code there is and would hide " +
                            "every later build. Devices that have it installed need one uninstall and reinstall.",
                    )
                    File(patchedRepoDir, "repo/$old").delete()
                }
                appConfig.recordPatchCheckedEntry(
                    schema = schema,
                    targetId = target.id,
                    cacheKey = cacheKey,
                    version = version,
                    patchId = attachment.patchId,
                    patchVersion = libEntry.version,
                    output = outputName,
                    versionCode = result.published?.versionCode,
                )
                recentFailures.remove(failureKey)
                true
            }
            is PatchApplier.ApplyResult.Failure -> {
                logger.error("${target.id}: morphe patch '${attachment.patchId}' failed for $version: ${result.error}")
                // Not recorded in the DB (that would hide the APK already
                // published for this version), only throttled in memory so a
                // persistent failure doesn't re-download the APK every run.
                recentFailures[failureKey(target.id, attachment.patchId, version, libEntry.version)] = Instant.now()
                false
            }
            is PatchApplier.ApplyResult.Unsupported -> {
                // Recorded as checked (with no APK) so the same version isn't
                // re-downloaded every pass, and so the reason shows up in the
                // admin UI's version list, where deleting the entry retries it.
                logger.warn("${target.id}: skipped $version for patch '${attachment.patchId}': ${result.reason}")
                appConfig.recordPatchCheckedEntry(
                    schema = schema,
                    targetId = target.id,
                    cacheKey = cacheKey,
                    version = version,
                    patchId = attachment.patchId,
                    patchVersion = libEntry.version,
                    output = PatchUpdatePolicy.SKIPPED_PREFIX + result.reason,
                )
                false
            }
        }
    }

    /** Replaces [destination] in one step where the filesystem allows it, so
     * the F-Droid index never sees a half-copied APK. */
    private fun moveIntoRepo(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** When an attachment doesn't specify supported_versions, fall back to
     * what the .mpp file itself declares (via [PatchLibrary]) for the
     * target's package_name: one [AppVersionSupport] per patch that names the
     * package and is enabled under [selection] (the attachment's
     * patch_selection, else the patch's own default) - null when the file
     * can't be read or no enabled patch names the package. They're combined
     * by [AppVersionSupport.mergedPatchableVersions], which also applies the
     * attachment's experimental opt-in. */
    private fun deriveSupportedVersions(
        libEntry: AppConfig.PatchLibraryEntry,
        packageName: String,
        selection: Map<String, Boolean>,
    ): List<AppVersionSupport>? {
        val patchFile = File(patchesDir, libEntry.file)
        if (!patchFile.exists()) return null

        val patches = try {
            patchLibrary.inspect(patchFile)
        } catch (e: Exception) {
            logger.warn("Could not read supported versions from '${libEntry.id}': $e")
            return null
        }

        // Without a configured package name, fall back to the first package
        // the bundle names, as before.
        val pkgName = packageName.ifBlank { patches.firstNotNullOfOrNull { it.packages.firstOrNull()?.packageName } }
            ?: return null
        val supports = patches
            .filter { patch -> patch.name?.let { selection[it] } ?: patch.enabled }
            .mapNotNull { patch -> patch.packages.firstOrNull { it.packageName == pkgName }?.toVersionSupport() }
        return supports.ifEmpty { null }
    }

    /** An exact entry matches only itself; a `*`/glob pattern matches any
     * version except the app's own alpha/beta builds (APKMirror's feed lists
     * them as e.g. "20.41.33 beta"), which would otherwise rank above the
     * current stable release and get patched whenever a bundle accepts any
     * version. Pin a beta explicitly to patch it. */
    internal fun matchesSupportedVersion(version: String, supportedVersions: List<String>): Boolean {
        if (supportedVersions.isEmpty()) return false
        return supportedVersions.any { pattern ->
            pattern == version ||
                (!PRE_RELEASE_RE.containsMatchIn(version) && (pattern == "*" || globToRegex(pattern).matches(version)))
        }
    }

    /** Keeps a version string usable as part of a file name - the
     * "Patch specific version" form takes it as free text. */
    private fun fileSafe(version: String): String = version.replace(UNSAFE_FILE_CHARS_RE, "_")

    /** Regex.escape wraps the whole string in \Q...\E, so replacing an
     * escaped `\*` in its output (what this used to do) never matched and
     * every glob other than a bare `*` silently matched nothing. Escape the
     * literal runs one by one instead. */
    private fun globToRegex(glob: String): Regex = Regex(
        glob.split('*').joinToString(".*") { part ->
            part.split('?').joinToString(".") { literal -> if (literal.isEmpty()) "" else Regex.escape(literal) }
        },
    )

    companion object {
        private const val MAX_VERSIONS_PER_APP = 3

        /** Bounds the page requests one attachment can cause per check. */
        private const val MAX_OFF_FEED_LOOKUPS = 3
        private val PRE_RELEASE_RE = Regex("""(?<![a-z])(alpha|beta)""", RegexOption.IGNORE_CASE)
        private val UNSAFE_FILE_CHARS_RE = Regex("""[^A-Za-z0-9._+ -]""")

        /** How long a failed (version, bundle version) combo waits before a
         * scheduled run tries it again, so a broken download or patch doesn't
         * re-download the APK on every run. "Patch now" ignores it. */
        private val FAILED_RETRY_INTERVAL: Duration = Duration.ofHours(6)
    }
}
