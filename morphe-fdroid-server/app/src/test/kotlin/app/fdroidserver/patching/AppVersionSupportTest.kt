package app.fdroidserver.patching

import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppVersionSupportTest {

    private val pkg = "com.example.app"

    private fun patchFor(vararg targets: AppTarget) = bytecodePatch(name = "Example") {
        compatibleWith(Compatibility(name = "Example app", packageName = pkg, targets = targets.toList()))
    }

    @Test
    fun `experimental specific versions are only patchable when included`() {
        val support = patchFor(
            AppTarget(version = "2.0", isExperimental = true),
            AppTarget(version = "1.0"),
        ).appVersionSupport().getValue(pkg)

        assertEquals(listOf("2.0", "1.0"), support.versions)
        assertEquals(listOf("2.0"), support.experimentalVersions)
        assertEquals(listOf("1.0"), support.patchableVersions(includeExperimental = false))
        assertEquals(listOf("2.0", "1.0"), support.patchableVersions(includeExperimental = true))
    }

    @Test
    fun `an experimental any-version target opens every version only when included`() {
        val patch = patchFor(
            AppTarget(version = null, isExperimental = true),
            AppTarget(version = "1.0"),
        )
        val support = patch.appVersionSupport().getValue(pkg)

        assertFalse(support.anyVersion)
        assertTrue(support.anyVersionExperimental)
        assertEquals(listOf("1.0"), support.patchableVersions(includeExperimental = false))
        assertEquals(listOf("*"), support.patchableVersions(includeExperimental = true))

        assertTrue(patch.supportsAppVersion(pkg, "1.0", includeExperimental = false))
        assertFalse(patch.supportsAppVersion(pkg, "3.0", includeExperimental = false))
        assertTrue(patch.supportsAppVersion(pkg, "3.0", includeExperimental = true))
    }

    @Test
    fun `a stable any-version target alongside listed versions allows every version`() {
        val patch = patchFor(AppTarget(version = null), AppTarget(version = "1.0"))

        assertEquals(listOf("*"), patch.appVersionSupport().getValue(pkg).patchableVersions(includeExperimental = false))
        assertTrue(patch.supportsAppVersion(pkg, "9.9", includeExperimental = false))
    }

    @Test
    fun `experimental-only declarations yield nothing unless included`() {
        val patch = patchFor(AppTarget(version = null, isExperimental = true))
        val support = patch.appVersionSupport().getValue(pkg)

        assertEquals(emptyList<String>(), support.patchableVersions(includeExperimental = false))
        assertFalse(patch.supportsAppVersion(pkg, "1.0", includeExperimental = false))
        assertTrue(patch.supportsAppVersion(pkg, "1.0", includeExperimental = true))
    }

    @Test
    fun `other packages and universal patches`() {
        val patch = patchFor(AppTarget(version = "1.0"))
        assertFalse(patch.supportsAppVersion("com.other", "1.0", includeExperimental = true))

        val universal = bytecodePatch(name = "Universal") {}
        assertTrue(universal.supportsAppVersion(pkg, "1.0", includeExperimental = false))
    }

    // --- mergedPatchableVersions -----------------------------------------

    private fun support(vararg versions: String, experimental: List<String> = emptyList(), any: Boolean = false) =
        AppVersionSupport(versions.toList() + experimental, experimental, anyVersion = any, anyVersionExperimental = false)

    @Test
    fun `an any-version patch doesn't widen what the version-restricted patches support`() {
        val merged = AppVersionSupport.mergedPatchableVersions(
            listOf(support(any = true), support("20.4", "20.5"), support("20.4", "20.5")),
            includeExperimental = false,
        )
        assertEquals(listOf("20.4", "20.5"), merged)
    }

    @Test
    fun `versions most patches support win`() {
        val merged = AppVersionSupport.mergedPatchableVersions(
            listOf(support("20.4", "20.5", "20.6"), support("20.4", "20.5", "20.6"), support("20.4", "20.5")),
            includeExperimental = false,
        )
        assertEquals(listOf("20.4", "20.5"), merged)
    }

    @Test
    fun `only any-version patches yield the wildcard`() {
        assertEquals(listOf("*"), AppVersionSupport.mergedPatchableVersions(listOf(support(any = true)), false))
    }

    @Test
    fun `experimental versions join the merge only when included`() {
        val supports = listOf(support("20.4", experimental = listOf("20.6")), support("20.4", experimental = listOf("20.6")))
        assertEquals(listOf("20.4"), AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = false))
        assertEquals(listOf("20.4", "20.6"), AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = true))
    }

    @Test
    fun `experimental-only patches yield nothing without the opt-in`() {
        val supports = listOf(support(experimental = listOf("20.6")))
        assertTrue(AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = false).isEmpty())
    }

    @Test
    fun `most patches accepting any version experimentally opens every version when included`() {
        val anyExperimental = AppVersionSupport(listOf("20.4"), emptyList(), anyVersion = false, anyVersionExperimental = true)
        val supports = listOf(anyExperimental, anyExperimental, support("20.4"))
        assertEquals(listOf("*"), AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = true))
        // Without the opt-in they're limited to what they name.
        assertEquals(listOf("20.4"), AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = false))
    }

    @Test
    fun `a minority accepting any version experimentally doesn't widen the list`() {
        val anyExperimental = AppVersionSupport(listOf("20.4"), emptyList(), anyVersion = false, anyVersionExperimental = true)
        val supports = listOf(anyExperimental, support("20.4", "20.5"), support("20.4", "20.5"))
        assertEquals(listOf("20.4"), AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = true))
    }

    // Piko's layout: a larger set for one old X version, a "NewX" set for the
    // current ones, and one patch that supports both.
    private val oldVersion = "12.19.1-release.0"
    private val newVersions = listOf("12.47.0-prod.01", "12.48.1-prod.01")

    @Test
    fun `a separate patch set for newer versions wins over a larger one for an old version`() {
        val supports = List(73) { support(oldVersion) } +
            List(48) { support(*newVersions.toTypedArray()) } +
            support(oldVersion, *newVersions.toTypedArray())
        assertEquals(newVersions, AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = false))
        assertEquals(newVersions, AppVersionSupport.mergedPatchableVersions(supports.reversed(), includeExperimental = false))
    }

    @Test
    fun `a separate patch set for older versions doesn't win`() {
        val supports = List(5) { support("2.0") } + List(4) { support("1.0") }
        assertEquals(listOf("2.0"), AppVersionSupport.mergedPatchableVersions(supports, includeExperimental = false))
    }

    @Test
    fun `a few stray patches for a newer version don't count as a separate set`() {
        val lone = List(3) { support("1.0") } + support("2.0")
        assertEquals(listOf("1.0"), AppVersionSupport.mergedPatchableVersions(lone, includeExperimental = false))

        val few = List(20) { support("1.0") } + List(2) { support("2.0") }
        assertEquals(listOf("1.0"), AppVersionSupport.mergedPatchableVersions(few, includeExperimental = false))
    }

    // --- supportsForcedVersion -------------------------------------------

    @Test
    fun `a forced version runs only the patches for it when some name it`() {
        val old = patchFor(AppTarget(version = "1.0"))
        val new = patchFor(AppTarget(version = "2.0", isExperimental = true))
        val any = patchFor(AppTarget(version = null))
        val universal = bytecodePatch(name = "Universal") {}
        val selected = listOf(old, new, any, universal)

        assertFalse(old.supportsForcedVersion(selected, pkg, "2.0"))
        assertTrue(new.supportsForcedVersion(selected, pkg, "2.0"))
        assertTrue(any.supportsForcedVersion(selected, pkg, "2.0"))
        assertTrue(universal.supportsForcedVersion(selected, pkg, "2.0"))
    }

    @Test
    fun `a forced version no selected patch names runs them all`() {
        val old = patchFor(AppTarget(version = "1.0"))
        val new = patchFor(AppTarget(version = "2.0"))
        val any = patchFor(AppTarget(version = null))

        assertTrue(old.supportsForcedVersion(listOf(old, new, any), pkg, "3.0"))
        assertTrue(new.supportsForcedVersion(listOf(old, new, any), pkg, "3.0"))
        // "new" names 2.0 but was deselected, so it doesn't count.
        assertTrue(old.supportsForcedVersion(listOf(old, any), pkg, "2.0"))
    }
}
