package com.example.teleprompter

import com.example.teleprompter.update.UpdateInfo
import com.example.teleprompter.update.UpdateManifest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    private fun info(versionName: String = "1.5.0", versionCode: Int = 7) = UpdateInfo(
        versionName = versionName,
        versionCode = versionCode,
        notes = "",
        apkUrl = "https://example.com/app.apk",
        apkSha256 = "",
        apkFileName = "app.apk"
    )

    @Test
    fun newerVersionCode_isOfferedAsUpdate() {
        assertTrue(UpdateManifest.isNewer(6, "1.4.1", info("1.5.0", 7)))
    }

    @Test
    fun sameVersionCode_isNotOffered() {
        assertFalse(UpdateManifest.isNewer(7, "1.5.0", info("1.5.0", 7)))
    }

    @Test
    fun olderVersionCode_isNotOffered() {
        assertFalse(UpdateManifest.isNewer(7, "1.5.0", info("1.4.1", 6)))
    }

    @Test
    fun versionNameFallback_whenVersionCodeMissing() {
        assertTrue(UpdateManifest.isNewer(0, "1.4.1", info("1.5.0", 0)))
        assertFalse(UpdateManifest.isNewer(0, "1.5.0", info("1.4.1", 0)))
        assertFalse(UpdateManifest.isNewer(0, "1.5.0", info("v1.5.0", 0)))
    }

    @Test
    fun compareVersionNames_handlesMultiDigitSegments() {
        assertTrue(UpdateManifest.compareVersionNames("1.10.0", "1.9.9") > 0)
        assertTrue(UpdateManifest.compareVersionNames("2.0", "1.99.99") > 0)
        assertTrue(UpdateManifest.compareVersionNames("1.5.0", "1.5") == 0)
        assertTrue(UpdateManifest.compareVersionNames("1.5.1", "1.5.0") > 0)
    }
}
