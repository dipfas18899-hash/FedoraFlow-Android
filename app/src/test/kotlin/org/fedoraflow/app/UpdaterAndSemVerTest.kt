package org.fedoraflow.app

import org.fedoraflow.app.updater.GitHubUpdateClient
import org.fedoraflow.app.updater.ReleaseAssetInfo
import org.fedoraflow.app.updater.SemVer
import org.fedoraflow.app.updater.UpdateAssetSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterAndSemVerTest {

    @Test
    fun semVer_parsesValidAndRejectsInvalidTags() {
        assertEquals(SemVer(1, 1, 0), SemVer.parseOrNull("v1.1.0"))
        assertEquals(SemVer(2, 10, 3), SemVer.parseOrNull("2.10.3+build.42"))
        assertEquals(SemVer(1, 2, 0, "rc.1"), SemVer.parseOrNull("v1.2.0-rc.1"))
        assertNull(SemVer.parseOrNull("latest"))
        assertNull(SemVer.parseOrNull("v1.2"))
        assertNull(SemVer.parseOrNull(""))
        assertNull(SemVer.parseOrNull(null))
    }

    @Test
    fun semVer_ordersNumericAndPreReleaseCorrectly() {
        assertTrue(SemVer.isNewer("v1.1.1", "1.1.0"))
        assertTrue(SemVer.isNewer("v1.2.0", "1.1.9"))
        assertTrue(SemVer.isNewer("v2.0.0", "1.99.99"))
        assertFalse(SemVer.isNewer("v1.1.0", "1.1.0"))
        assertFalse(SemVer.isNewer("v1.0.9", "1.1.0"))
        assertFalse(SemVer.isNewer("latest", "1.1.0"))

        // Stable release outranks pre-release with the same numeric version
        assertTrue(SemVer.isNewer("v1.2.0", "1.2.0-rc.1"))
        assertFalse(SemVer.isNewer("v1.2.0-beta.2", "1.2.0"))
        assertTrue(SemVer.isNewer("v1.2.0-beta.10", "1.2.0-beta.2"))
        assertTrue(SemVer.isNewer("v1.2.0-rc.1", "1.2.0-beta.9"))
    }

    @Test
    fun assetSelector_prefersDebugForDebugBuildsAndFiltersForeignAbis() {
        val assets = listOf(
            ReleaseAssetInfo("FedoraFlow-v1.2.0-x86_64-debug.apk", "https://example.com/x86.apk", 10L),
            ReleaseAssetInfo("FedoraFlow-v1.2.0-release-unsigned.apk", "https://example.com/rel-unsigned.apk", 20L),
            ReleaseAssetInfo("FedoraFlow-v1.2.0-debug.apk", "https://example.com/debug.apk", 30L),
            ReleaseAssetInfo("notes.txt", "https://example.com/notes.txt", 5L)
        )

        val forDebug = UpdateAssetSelector.selectBestApk(assets, preferDebugSigned = true)
        assertEquals("FedoraFlow-v1.2.0-debug.apk", forDebug?.name)

        // With only unsigned release + debug, non-debug builds still fall back to signed debug APK.
        val forReleaseNoSigned = UpdateAssetSelector.selectBestApk(assets, preferDebugSigned = false)
        assertEquals("FedoraFlow-v1.2.0-debug.apk", forReleaseNoSigned?.name)

        val withSignedRelease = assets + ReleaseAssetInfo(
            "FedoraFlow-v1.2.0-release.apk",
            "https://example.com/rel-signed.apk",
            25L
        )
        val forReleaseSigned = UpdateAssetSelector.selectBestApk(withSignedRelease, preferDebugSigned = false)
        assertEquals("FedoraFlow-v1.2.0-release.apk", forReleaseSigned?.name)

        assertNull(
            UpdateAssetSelector.selectBestApk(
                listOf(ReleaseAssetInfo("checksums.txt", "https://example.com/c.txt", 1L)),
                preferDebugSigned = true
            )
        )
    }

    @Test
    fun githubUpdateClient_parsesNewerReleaseAndSkipsDraftsPrereleasesOrOlder() {
        val client = GitHubUpdateClient(
            repository = "dipfas18899-hash/FedoraFlow-Android",
            currentVersion = "1.1.0",
            preferDebugSigned = true
        )

        val newerJson = """
            {
              "tag_name": "v1.2.0",
              "name": "FedoraFlow v1.2.0",
              "body": "## Changes\n- Faster display\n- Bug fixes",
              "html_url": "https://github.com/dipfas18899-hash/FedoraFlow-Android/releases/tag/v1.2.0",
              "draft": false,
              "prerelease": false,
              "assets": [
                {
                  "name": "FedoraFlow-v1.2.0-debug.apk",
                  "browser_download_url": "https://github.com/dipfas18899-hash/FedoraFlow-Android/releases/download/v1.2.0/FedoraFlow-v1.2.0-debug.apk",
                  "size": 78000000
                },
                {
                  "name": "insecure.apk",
                  "browser_download_url": "http://example.com/insecure.apk",
                  "size": 100
                }
              ]
            }
        """.trimIndent()

        val update = client.parseReleaseIfNewer(newerJson)
        assertNotNull(update)
        assertEquals("v1.2.0", update?.tagName)
        assertEquals("1.2.0", update?.versionName)
        assertEquals("FedoraFlow-v1.2.0-debug.apk", update?.apkAsset?.name)
        assertEquals(78000000L, update?.apkAsset?.sizeBytes)

        val sameVersionJson = newerJson.replace("\"v1.2.0\"", "\"v1.1.0\"")
        assertNull(client.parseReleaseIfNewer(sameVersionJson))

        val draftJson = newerJson.replace("\"draft\": false", "\"draft\": true")
        assertNull(client.parseReleaseIfNewer(draftJson))

        val prereleaseJson = newerJson.replace("\"prerelease\": false", "\"prerelease\": true")
        assertNull(client.parseReleaseIfNewer(prereleaseJson))

        val nonSemverTagJson = newerJson.replace("\"tag_name\": \"v1.2.0\"", "\"tag_name\": \"latest\"")
        assertNull(client.parseReleaseIfNewer(nonSemverTagJson))
    }
}
