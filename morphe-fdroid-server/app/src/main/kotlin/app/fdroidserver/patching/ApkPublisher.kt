package app.fdroidserver.patching

import app.morphe.patcher.apk.ApkUtils
import com.android.apksig.ApkVerifier
import com.reandroid.apk.ApkModule
import com.reandroid.archive.writer.ZipAligner
import java.io.File

/**
 * Turns the engine's unsigned output into the APK that goes into the repo:
 * gives it its [PublishedVersionCode], signs it, and checks the signature the
 * way `fdroid update` will.
 */
object ApkPublisher {

    data class Published(val versionCode: Int, val newerPublished: String?, val superseded: List<String>)

    /** The patcher signs with APK Signature Scheme v2 only, which Android 7
     * (API 24) introduced. */
    private const val V2_MIN_SDK = 24

    /** A patch may keep the original v2 signature, leaving ours in v3. */
    private const val V3_MIN_SDK = 28

    private const val LIBRARY_ALIGNMENT = 16384
    private const val DEFAULT_ALIGNMENT = 4

    fun publish(
        unsignedApk: File,
        outputApk: File,
        repoDir: File,
        targetId: String,
        recorded: List<PublishedVersionCode.Build>,
        signing: PatchApplier.SigningConfig,
    ): Published {
        // Checked first, because the patcher creates a missing keystore, and
        // an APK signed with a new key can't update the installed one.
        require(signing.keystoreFile.isFile) { "Keystore file not found at ${signing.keystoreFile.absolutePath}" }

        var errors: List<String> = emptyList()
        for (minSdk in listOf(V2_MIN_SDK, V3_MIN_SDK)) {
            val published = writeManifest(unsignedApk, outputApk, repoDir, targetId, recorded, minSdk)
            ApkUtils.signApk(
                outputApk, outputApk, signing.signerName,
                ApkUtils.KeyStoreDetails(
                    signing.keystoreFile, signing.keystorePassword, signing.keyAlias, signing.keyPassword,
                ),
            )
            val result = ApkVerifier.Builder(outputApk).build().verify()
            if (result.isVerified) return published
            errors = result.errors.map { it.toString() }
        }
        outputApk.delete()
        error("the signed APK does not verify: ${errors.joinToString("; ")}")
    }

    /**
     * Only the manifest entry changes; every other entry is copied as it is.
     *
     * The minimum Android version is raised to [minSdk] when the app declares
     * a lower one. Such an APK could not be installed below it anyway, and
     * `fdroid update` checks the signature for every version the manifest
     * claims: left as it was, the build counts as badly signed and is moved
     * to the archive instead of being listed.
     */
    private fun writeManifest(
        input: File,
        output: File,
        repoDir: File,
        targetId: String,
        recorded: List<PublishedVersionCode.Build>,
        minSdk: Int,
    ): Published =
        ApkModule.loadApkFile(input).use { module ->
            val manifest = module.androidManifest
            val builds = PublishedVersionCode.publishedBuilds(repoDir, targetId, manifest.packageName)
            val assigned = PublishedVersionCode.assign(
                manifest.versionCode ?: 0, manifest.versionName.orEmpty(), builds + recorded,
            )
            manifest.setVersionCode(assigned.versionCode)
            if ((manifest.minSdkVersion ?: 1) < minSdk) manifest.setMinSdkVersion(minSdk)
            manifest.refreshFull()

            output.absoluteFile.parentFile.mkdirs()
            module.createApkFileWriter(output).apply {
                zipAligner = ZipAligner().apply {
                    setDefaultAlignment(DEFAULT_ALIGNMENT)
                    setFileAlignment({ it.endsWith(".so") }, LIBRARY_ALIGNMENT)
                }
            }.write()
            Published(
                assigned.versionCode,
                assigned.newerPublished,
                PublishedVersionCode.supersededBuilds(builds, targetId),
            )
        }
}
