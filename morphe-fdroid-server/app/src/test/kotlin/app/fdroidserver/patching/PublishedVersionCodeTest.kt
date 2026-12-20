package app.fdroidserver.patching

import app.fdroidserver.patching.PublishedVersionCode.Build
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PublishedVersionCodeTest {

    private val pinned = Int.MAX_VALUE

    private fun build(version: String, code: Long) = Build("app__patch__$version.apk", version, code)

    private fun code(apkCode: Int, version: String, vararg published: Build) =
        PublishedVersionCode.assign(apkCode, version, published.toList()).versionCode

    @Test
    fun `a first build keeps the app's own code`() {
        assertEquals(1139, code(1139, "0.1307.0"))
    }

    @Test
    fun `a newer app version keeps its own code when that is already higher`() {
        assertEquals(1200, code(1200, "2.0", build("1.0", 1100)))
    }

    @Test
    fun `patching the same version again raises the code every time`() {
        assertEquals(1140, code(1139, "0.1307.0", build("0.1307.0", 1139)))
        assertEquals(1141, code(1139, "0.1307.0", build("0.1307.0", 1140)))
    }

    @Test
    fun `the next app version goes above the raised codes of the one before`() {
        assertEquals(1143, code(1140, "0.1308.0", build("0.1307.0", 1142)))
    }

    @Test
    fun `builds pinned to the highest code can still be updated`() {
        val first = code(pinned, "456.0")
        assertTrue(first > 2_100_000_000 && first < pinned)
        assertEquals(first + 1, code(pinned, "456.0", build("456.0", first.toLong())))
        assertEquals(first + 1, code(pinned, "458.0", build("456.0", first.toLong())))
    }

    @Test
    fun `builds published with the highest code don't count`() {
        assertEquals(code(pinned, "458.0"), code(pinned, "458.0", build("456.0", pinned.toLong())))
    }

    @Test
    fun `turning a pinning patch off still counts as an update`() {
        assertEquals(2_100_000_006, code(5000, "2.0", build("1.0", 2_100_000_005)))
    }

    @Test
    fun `an older app version stays below the newer one`() {
        val published = listOf(build("21.38.123", 1_561_297_201), build("21.23.492", 1_561_177_001))
        val assigned = PublishedVersionCode.assign(1_561_177_001, "21.23.492", published)
        assertEquals(1_561_177_002, assigned.versionCode)
        assertEquals("21.38.123", assigned.newerPublished)
    }

    @Test
    fun `an older app version with no room takes the highest free code below the newer one`() {
        val published = arrayOf(build("3.0", 12), build("2.0", 11), build("1.0", 10))
        assertEquals(9, code(10, "1.0", *published))
    }

    @Test
    fun `the newest app version reports nothing above it`() {
        assertNull(PublishedVersionCode.assign(5, "2.0", listOf(build("1.0", 4))).newerPublished)
    }

    @Test
    fun `only the target's own pinned builds are superseded`() {
        val builds = listOf(
            Build("instagram__picko__1.apk", "1", pinned.toLong()),
            Build("instagram__picko__2.apk", "2", 2_100_000_001),
            Build("other__picko__1.apk", "1", pinned.toLong()),
        )
        assertEquals(listOf("instagram__picko__1.apk"), PublishedVersionCode.supersededBuilds(builds, "instagram"))
    }
}
