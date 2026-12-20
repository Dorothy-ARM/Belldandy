package moe.antimony.hoshi.features.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BelldandyUpdatesTest {
    private val tag = "en-v1.5.0-10"
    private val version = "1.5.0-en.9"
    private val base = BelldandyUpdates.Website
    private val name = "Belldandy-release-arm64-v8a.apk"
    private val abi = listOf("arm64-v8a", "armeabi-v7a")
    private val asset = GitHubReleaseAsset(name, "$base/releases/download/$tag/$name", "sha256:" + "a".repeat(64))
    private val release = GitHubRelease(tag, "$base/releases/tag/$tag", listOf(asset))

    @Test
    fun comparesForkRevisionsNumericallyAcrossStableUpdates() {
        val update = requireNotNull(release.availableUpdateOrNull(version, abi))
        assertEquals("1.5.0-en.10", update.versionName)
        assertEquals(asset.browserDownloadUrl, update.downloadUrl)
        assertEquals("a".repeat(64), update.sha256)
        assertTrue(AppVersion.parse("en-v1.5.1-1")!! > AppVersion.parse(update.versionName)!!)
        assertNull(release.availableUpdateOrNull(update.versionName, abi))
        assertNull(release.availableUpdateOrNull("1.5.1-en.1", abi))
        assertNull(AppVersion.parse("en-v1.5.0-99999999999999"))
        assertNull(AppVersion.parse("en-v1.5.0-10-rc1"))
    }

    @Test
    fun refusesWrongChannelAbiOriginAndUnverifiableAssets() {
        assertNull(release.availableUpdateOrNull("1.4.0", abi))
        assertNull(release.availableUpdateOrNull(version, listOf("x86_64")))
        assertNull(release.copy(htmlUrl = "https://example.com").availableUpdateOrNull(version, abi))
        for (bad in listOf(asset.copy(name = "Hoshi-Reader-v1.5.0-arm64-v8a.apk"),
            asset.copy(digest = null), asset.copy(digest = "bad"), asset.copy(browserDownloadUrl = "https://example.com/$name"))) {
            assertNull(release.copy(assets = listOf(bad)).availableUpdateOrNull(version, abi))
        }
        assertFalse(AppVersion.parse("v2.0.0")!!.sameChannel(AppVersion.parse(version)!!))
        for (flag in listOf("draft", "prerelease")) {
            val json = """{"tag_name":"$tag","html_url":"$base/releases/tag/$tag","$flag":true}"""
            assertTrue(runCatching { GitHubReleaseJson.parse(json) }.isFailure)
        }
    }
}
