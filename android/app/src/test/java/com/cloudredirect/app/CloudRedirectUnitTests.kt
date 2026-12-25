package com.cloudredirect.app

import com.cloudredirect.app.bridge.CloudRedirectBridgeProvider
import com.cloudredirect.app.core.OAuthProviderService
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
}
