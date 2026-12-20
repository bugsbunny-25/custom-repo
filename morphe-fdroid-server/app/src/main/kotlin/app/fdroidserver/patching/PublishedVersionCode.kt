package app.fdroidserver.patching

import app.morphe.patcher.apk.ApkManifest
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Decides the `versionCode` a patched build is published with.
 *
 * An F-Droid client offers an update only when the version code goes up, and
 * the code an APK arrives with doesn't reliably do that:
 *  - the same app version patched again with a newer bundle keeps its code;
 *  - patches that stop Play Store updates set every build to [PINNED_CODE].
 *
 * So the code is assigned here, for every app and bundle: an app's own code
 * is kept when it is already above everything published for that version or
 * an older one, and otherwise the next free code is used. A build of an
 * *older* app version than one already published stays below it, because
 * Android would otherwise install it over newer app data.
 *
 * What was published is read from the APKs in the repo, plus the codes the
 * server recorded: a build whose APK was deleted can still be installed.
 */
object PublishedVersionCode {

    @Serializable
    data class Build(val fileName: String, val versionName: String, val versionCode: Long)

    /** [newerPublished] is the app version that keeps this build from being
     * offered as an update, or null when this is the newest one. */
    data class Assignment(val versionCode: Int, val newerPublished: String?)

    /** The highest code Android has, which "disable Play Store updates"
     * patches use. Nothing can be an update to it, so it's never published. */
    const val PINNED_CODE = Int.MAX_VALUE

    /** Google Play accepts no code above this. A build whose patches asked
     * for [PINNED_CODE] gets one from above it, so Play still has no update
     * for it and there is room to count up. */
    private const val PLAY_MAX_CODE = 2_100_000_000L

    private val logger = LoggerFactory.getLogger(PublishedVersionCode::class.java.name)

    fun assign(apkCode: Int, versionName: String, published: List<Build>): Assignment {
        val counted = published.filter { it.versionCode < PINNED_CODE }
        // Versions that can't be ordered count as older: the build just made
        // is the one the server chose as current.
        val (newer, others) = counted.partition { (VersionOrder.compare(it.versionName, versionName) ?: -1) > 0 }

        val own = if (apkCode == PINNED_CODE) PLAY_MAX_CODE + 1 else apkCode.toLong().coerceAtLeast(1)
        val next = maxOf(own, (others.maxOfOrNull { it.versionCode } ?: 0) + 1)
        val lowestNewer = newer.minByOrNull { it.versionCode }

        val code = if (lowestNewer == null || next < lowestNewer.versionCode) {
            next
        } else {
            val used = counted.map { it.versionCode }.toSet()
            generateSequence(lowestNewer.versionCode - 1) { it - 1 }.first { it !in used }
        }
        check(code in 1 until PINNED_CODE.toLong()) { "no version code left for $versionName (next would be $code)" }
        return Assignment(code.toInt(), newer.maxByOrNull { it.versionCode }?.versionName)
    }

    /** The builds in [repoDir] a new build of [targetId] has to be ordered
     * against: the target's own files, and any other file of the same app. */
    fun publishedBuilds(repoDir: File, targetId: String, packageName: String): List<Build> =
        repoDir.listFiles { f -> f.isFile && f.extension == "apk" }.orEmpty().mapNotNull { file ->
            val manifest = try {
                ApkManifest.of(file)
            } catch (e: Exception) {
                logger.warn("Could not read the manifest of ${file.name}, ignoring its version code: $e")
                return@mapNotNull null
            }
            if (!belongsTo(file, targetId) && manifest.packageName != packageName) return@mapNotNull null
            // F-Droid only reads the lower half of a long version code.
            Build(file.name, manifest.versionName.orEmpty(), manifest.versionCode and 0xFFFFFFFFL)
        }

    /** The target's own builds that were published with [PINNED_CODE] before
     * codes were assigned here. While one is in the repo, clients see it as
     * the newest build for good. */
    fun supersededBuilds(published: List<Build>, targetId: String): List<String> =
        published.filter { it.versionCode >= PINNED_CODE && belongsTo(File(it.fileName), targetId) }.map { it.fileName }

    private fun belongsTo(file: File, targetId: String): Boolean = file.name.startsWith("${targetId}__")
}
