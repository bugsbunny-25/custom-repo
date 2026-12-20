package app.fdroidserver.patching

import app.morphe.patcher.apk.ApkManifest
import com.android.apksig.ApkVerifier
import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ApkPublisherTest {

    private fun apk(file: File, versionName: String, code: Int, minSdk: Int) = file.also {
        val module = ApkModule()
        val manifest = AndroidManifestBlock.empty()
        manifest.packageName = "com.example.app"
        manifest.setVersionCode(code)
        manifest.versionName = versionName
        manifest.setMinSdkVersion(minSdk)
        manifest.refreshFull()
        module.setManifest(manifest)
        module.add(ByteInputSource(ByteArray(64) { 1 }, "classes.dex"))
        module.writeApk(file)
    }

    private fun signing(dir: File): PatchApplier.SigningConfig {
        val keystore = File(dir, "test.p12")
        if (!keystore.exists()) {
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val process = ProcessBuilder(
                keytool, "-genkeypair", "-keystore", keystore.path, "-storetype", "PKCS12", "-storepass", "testtest",
                "-alias", "test", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=test", "-validity", "3650",
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
        }
        return PatchApplier.SigningConfig(keystore, "testtest", "test", "testtest", "test")
    }

    @Test
    fun `each build of the same app version gets a higher code and a valid signature`(@TempDir dir: File) {
        val repo = File(dir, "repo").apply { mkdirs() }
        val input = apk(File(dir, "in.apk"), "1.0", 100, minSdk = 21)
        val output = File(repo, "app__patch__1.0.apk")

        val codes = (1..3).map {
            val staged = File(dir, "staged.apk")
            val published = ApkPublisher.publish(input, staged, repo, "app", emptyList(), signing(dir))
            staged.copyTo(output, overwrite = true)
            assertEquals(published.versionCode.toLong(), ApkManifest.of(output).versionCode)
            published.versionCode
        }

        assertEquals(listOf(100, 101, 102), codes)
        // No minimum version passed: checked for all the manifest claims, as fdroid does.
        assertTrue(ApkVerifier.Builder(output).build().verify().isVerified)
        assertEquals(24, ApkManifest.of(output).minSdkVersion)
        assertEquals("1.0", ApkManifest.of(output).versionName)
    }

    @Test
    fun `a higher minimum Android version is kept`(@TempDir dir: File) {
        val repo = File(dir, "repo").apply { mkdirs() }
        val output = File(dir, "out.apk")
        ApkPublisher.publish(apk(File(dir, "in.apk"), "1.0", 100, minSdk = 30), output, repo, "app", emptyList(), signing(dir))
        assertEquals(30, ApkManifest.of(output).minSdkVersion)
    }

    @Test
    fun `a missing keystore is an error, not a new key`(@TempDir dir: File) {
        val missing = File(dir, "missing.jks")
        assertThrows(IllegalArgumentException::class.java) {
            ApkPublisher.publish(
                apk(File(dir, "in.apk"), "1.0", 100, minSdk = 24), File(dir, "out.apk"), dir, "app", emptyList(),
                PatchApplier.SigningConfig(missing),
            )
        }
        assertFalse(missing.exists())
    }

    @Test
    fun `a recorded build counts after its APK was deleted`(@TempDir dir: File) {
        val repo = File(dir, "repo").apply { mkdirs() }
        val recorded = listOf(PublishedVersionCode.Build("app__patch__1.0.apk", "1.0", 107))
        val published = ApkPublisher.publish(
            apk(File(dir, "in.apk"), "1.0", 100, minSdk = 24), File(dir, "out.apk"), repo, "app", recorded, signing(dir),
        )
        assertEquals(108, published.versionCode)
    }
}
