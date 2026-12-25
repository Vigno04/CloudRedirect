package com.cloudredirect.app

import com.cloudredirect.app.bridge.CloudRedirectBridgeProvider
import com.cloudredirect.app.core.OAuthProviderService
import com.cloudredirect.app.core.PendingUploadStore
import com.cloudredirect.app.core.V4CloudClient
import com.cloudredirect.app.ui.model.compareSemVer
import com.cloudredirect.app.ui.model.extractZipSafely
import com.cloudredirect.app.ui.model.parseProfileStatsMap
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CloudRedirectUnitTests {

    @Test
    fun compareSemVer_handlesNumericPrereleaseAndStable() {
        assertTrue(compareSemVer("4.1.6", "4.1.5") > 0)
        assertTrue(compareSemVer("4.1.6", "4.1.6-rc.1") > 0)
        assertTrue(compareSemVer("4.1.6-beta.10", "4.1.6-beta.2") > 0)
        assertTrue(compareSemVer("4.1.6-beta10", "4.1.6-beta2") > 0)
        assertTrue(compareSemVer("v4.2.0", "4.1.9") > 0)
        assertEquals(0, compareSemVer("v4.1.6", "4.1.6"))
        assertTrue(compareSemVer("4.1.6-alpha.1", "4.1.6-beta.1") < 0)
    }

    @Test
    fun bridgeSegmentValidation_rejectsTraversalAndSpecialChars() {
        assertTrue(CloudRedirectBridgeProvider.isSafeBridgeSegment("steam"))
        assertTrue(CloudRedirectBridgeProvider.isSafeBridgeSegment("01007EF00011E000"))
        assertTrue(CloudRedirectBridgeProvider.isSafeBridgeSegment("profile_1.2-a"))

        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment(""))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment("."))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment(".."))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment("../etc/passwd"))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment("foo/bar"))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment("foo\\bar"))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment("foo:bar"))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment("a..b"))
        assertFalse(CloudRedirectBridgeProvider.isSafeBridgeSegment("has space"))
    }

    @Test
    fun bridgePathAndSteamSubPath_handleModernAndLegacyCallers() {
        assertEquals(
            Triple("cloud_in", "steam", "2893570"),
            CloudRedirectBridgeProvider.parseBridgeFilePath(listOf("cloud_in", "steam", "2893570"))
        )
        assertEquals(
            Triple("cloud_in", "steam", "2893570"),
            CloudRedirectBridgeProvider.parseBridgeFilePath(listOf("cloud_in", "2893570"))
        )
        assertEquals(
            Triple("cloud_out", "switch", "01007EF00011E000"),
            CloudRedirectBridgeProvider.parseBridgeFilePath(listOf("cloud_out", "switch", "01007EF00011E000"))
        )
        assertEquals(
            null,
            CloudRedirectBridgeProvider.parseBridgeFilePath(listOf("cloud_in", "../evil"))
        )
        assertEquals(
            "342344800",
            V4CloudClient.extractSteamAccountIdFromSubPath(
                "My Games/DRAGON QUEST I and II HD-2D Remake/Steam/76561198302610528"
            )
        )
        assertEquals(null, V4CloudClient.extractSteamAccountIdFromSubPath("My Games/NoSteamId"))
    }

    @Test
    fun htmlEscape_neutralizesXssPayloads() {
        val raw = "<script>alert('xss' & \"1\")</script>"
        val escaped = OAuthProviderService.htmlEscape(raw)
        assertEquals("&lt;script&gt;alert(&#39;xss&#39; &amp; &quot;1&quot;)&lt;/script&gt;", escaped)
    }

    @Test
    fun extractZipSafely_blocksZipSlipAndExtractsValidEntries() {
        val goodBuf = ByteArrayOutputStream()
        ZipOutputStream(goodBuf).use { zos ->
            zos.putNextEntry(ZipEntry("save/slot1.dat"))
            zos.write("hello".toByteArray())
            zos.closeEntry()
        }
        val tmpDir = Files.createTempDirectory("cr_zip_ok").toFile()
        try {
            val count = extractZipSafely(ByteArrayInputStream(goodBuf.toByteArray()), tmpDir)
            assertEquals(1, count)
            assertEquals("hello", tmpDir.resolve("save/slot1.dat").readText())
        } finally {
            tmpDir.deleteRecursively()
        }

        val evilBuf = ByteArrayOutputStream()
        ZipOutputStream(evilBuf).use { zos ->
            zos.putNextEntry(ZipEntry("../../evil.txt"))
            zos.write("pwn".toByteArray())
            zos.closeEntry()
        }
        val evilDir = Files.createTempDirectory("cr_zip_evil").toFile()
        try {
            extractZipSafely(ByteArrayInputStream(evilBuf.toByteArray()), evilDir)
            fail("Expected IOException for Zip-Slip entry")
        } catch (_: IOException) {
            // expected
        } finally {
            evilDir.deleteRecursively()
        }
    }

    @Test
    fun parseProfileStatsMap_parsesPlaytimeAndAchievements() {
        val json = JSONObject(
            """
            {
              "620": {
                "playtime": {
                  "minutes_forever": 125,
                  "minutes_2weeks": 30,
                  "last_played": 1700000000,
                  "windows": 100,
                  "android": 25,
                  "per_device": {
                    "Desktop": { "windows": 100, "days": { "19675": 60 } },
                    "__legacy_v3": { "windows": 10 }
                  }
                },
                "gse_achievements": {
                  "ACH_FIRST": { "earned": true, "earned_time": 1700000100 },
                  "ACH_LOCKED": { "earned": false, "earned_time": 0 }
                }
              }
            }
            """.trimIndent()
        )
        val parsed = parseProfileStatsMap(json)
        val p = parsed["620"]!!
        assertEquals(125L, p.minutesForever)
        assertEquals(100L, p.windowsMinutes)
        assertEquals(25L, p.androidMinutes)
        assertEquals(mapOf("Desktop" to 100L), p.perDevice)
        assertEquals(mapOf(19675L to 60L), p.days)
        assertEquals(1, p.achievements.size)
        assertEquals("ACH_FIRST", p.achievements[0].name)
    }

    @Test
    fun pendingUploadStore_persistsUpdatesAndRemovesSavesDurably() {
        val baseRoot = Files.createTempDirectory("cr_pending_root").toFile()
        val saveDir1 = Files.createTempDirectory("cr_save_v1").toFile()
        val saveDir2 = Files.createTempDirectory("cr_save_v2").toFile()
        try {
            saveDir1.resolve("slot0.sav").writeText("progress_v1")
            saveDir1.resolve("sub/meta.bin").apply { parentFile?.mkdirs(); writeText("meta1") }

            val first = PendingUploadStore.enqueueFromDirInRoot(
                baseRoot = baseRoot,
                system = "switch",
                localProfileId = "local-prof-1",
                cloudProfile = "main",
                gameId = "0100F2C0115B6000",
                source = "dev.eden.eden_emulator.nightly",
                saveDir = saveDir1,
                lastError = "invalid_grant: Token expired",
                authError = true,
                sessionStartTs = 1000L,
                sessionEndTs = 1600L
            )
            assertTrue(first != null)
            assertEquals(2, first!!.fileCount)
            assertTrue(first.authError)
            assertEquals(1, first.attempts)

            val found = PendingUploadStore.findForGameInRoot(baseRoot, "switch", "main", "local-prof-1", "0100F2C0115B6000")
            assertTrue(found != null)
            assertEquals(first.id, found!!.id)

            // Updating with newer save replaces files atomically and merges session bounds
            saveDir2.resolve("slot0.sav").writeText("progress_v2_longer")
            val second = PendingUploadStore.enqueueFromDirInRoot(
                baseRoot = baseRoot,
                system = "switch",
                localProfileId = "local-prof-1",
                cloudProfile = "main",
                gameId = "0100F2C0115B6000",
                source = "dev.eden.eden_emulator.nightly",
                saveDir = saveDir2,
                lastError = "offline",
                authError = false,
                sessionStartTs = 2000L,
                sessionEndTs = 2500L,
                baseCloudCn = 38L,
                launchedOffline = true
            )
            assertTrue(second != null)
            assertEquals(1, second!!.fileCount)
            assertEquals(2, second.attempts)
            assertEquals(1000L, second.sessionStartTs)
            assertEquals(2500L, second.sessionEndTs)
            assertEquals(38L, second.baseCloudCn)
            assertTrue(second.launchedOffline)
            assertEquals("progress_v2_longer", baseRoot.resolve("pending_uploads/${second.id}/files/slot0.sav").readText())
            assertFalse(baseRoot.resolve("pending_uploads/${second.id}/files/sub/meta.bin").exists())

            val conflicted = PendingUploadStore.recordConflictInRoot(
                baseRoot = baseRoot,
                item = second,
                cloudCn = 39L,
                cloudUpdatedAt = 1798039431L,
                cloudDeviceName = "PC_DAVIDE",
                cloudFileCount = 4,
                summaryError = "Differs from cloud CN #39 (PC_DAVIDE)"
            )
            assertTrue(conflicted.conflictDetected)
            assertTrue(conflicted.needsUserResolution)
            val reloaded = PendingUploadStore.listAllInRoot(baseRoot).single()
            assertTrue(reloaded.conflictDetected)
            assertEquals(39L, reloaded.conflictCloudCn)
            assertEquals("PC_DAVIDE", reloaded.conflictCloudDeviceName)
            assertEquals(4, reloaded.conflictCloudFileCount)

            PendingUploadStore.removeInRoot(baseRoot, second.id)
            assertTrue(PendingUploadStore.listAllInRoot(baseRoot).isEmpty())
        } finally {
            baseRoot.deleteRecursively()
            saveDir1.deleteRecursively()
            saveDir2.deleteRecursively()
        }
    }
}
