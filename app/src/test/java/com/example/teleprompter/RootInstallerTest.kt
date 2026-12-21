package com.example.teleprompter

import com.example.teleprompter.update.RootInstaller
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootInstallerTest {

    @Test
    fun buildInstallCommand_installsFromTempAndCleansUp() {
        val cmd = RootInstaller.buildInstallCommand(
            sourcePath = "/data/user/0/com.example.teleprompter/cache/updates/update-1.8.0.apk",
            userId = 0,
            tempPath = RootInstaller.TEMP_APK_PATH
        )
        assertTrue(cmd.startsWith("cp '/data/user/0/com.example.teleprompter/cache/updates/update-1.8.0.apk'"))
        assertTrue(cmd.contains("pm install -r --user 0 '/data/local/tmp/teleprompter_update.apk'"))
        assertTrue(cmd.contains("rm -f '/data/local/tmp/teleprompter_update.apk'"))
        assertTrue(cmd.contains("exit \$RC"))
        assertFalse(cmd.contains("download"))
    }

    @Test
    fun buildInstallCommand_escapesSingleQuotes() {
        val cmd = RootInstaller.buildInstallCommand(
            sourcePath = "/tmp/it's an update.apk",
            userId = 0,
            tempPath = "/data/local/tmp/tp.apk"
        )
        assertTrue(cmd.contains("'/tmp/it'\\''s an update.apk'"))
    }

    @Test
    fun buildInstallCommand_usesCurrentUserId() {
        val cmd = RootInstaller.buildInstallCommand(
            sourcePath = "/tmp/a.apk",
            userId = 10,
            tempPath = "/data/local/tmp/tp.apk"
        )
        assertTrue(cmd.contains("pm install -r --user 10 "))
    }
}
