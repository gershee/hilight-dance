package com.hilight.studio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RebootSetupTest {

    private val selfPkg = "com.hilight.studio"

    @Test
    fun `nextRebootStep orders prerequisites from install to Shizuku settings`() {
        // Not installed wins regardless of any other flag.
        assertEquals(
            RebootStep.INSTALL_SHIZUKU,
            nextRebootStep(
                RebootSetupStatus(
                    shizukuInstalled = false,
                    shizukuRunning = true,
                    appHasShizukuPermission = true,
                    shizukuHasWriteSecureSettings = true,
                    appHasWriteSecureSettings = true,
                    backendReachable = true,
                ),
            ),
        )

        // Installed but not running -> START_SHIZUKU.
        assertEquals(
            RebootStep.START_SHIZUKU,
            nextRebootStep(
                RebootSetupStatus(
                    shizukuInstalled = true,
                    shizukuRunning = false,
                    appHasShizukuPermission = true,
                    shizukuHasWriteSecureSettings = true,
                    appHasWriteSecureSettings = true,
                    backendReachable = true,
                ),
            ),
        )

        // Running but app lacks Shizuku permission -> ALLOW_SHIZUKU_ACCESS.
        assertEquals(
            RebootStep.ALLOW_SHIZUKU_ACCESS,
            nextRebootStep(
                RebootSetupStatus(
                    shizukuInstalled = true,
                    shizukuRunning = true,
                    appHasShizukuPermission = false,
                    shizukuHasWriteSecureSettings = true,
                    appHasWriteSecureSettings = true,
                    backendReachable = true,
                ),
            ),
        )

        // Missing WRITE_SECURE_SETTINGS on Shizuku -> GRANT.
        assertEquals(
            RebootStep.GRANT,
            nextRebootStep(
                RebootSetupStatus(
                    shizukuInstalled = true,
                    shizukuRunning = true,
                    appHasShizukuPermission = true,
                    shizukuHasWriteSecureSettings = false,
                    appHasWriteSecureSettings = true,
                    backendReachable = true,
                ),
            ),
        )

        // Missing WRITE_SECURE_SETTINGS on this app -> GRANT.
        assertEquals(
            RebootStep.GRANT,
            nextRebootStep(
                RebootSetupStatus(
                    shizukuInstalled = true,
                    shizukuRunning = true,
                    appHasShizukuPermission = true,
                    shizukuHasWriteSecureSettings = true,
                    appHasWriteSecureSettings = false,
                    backendReachable = true,
                ),
            ),
        )

        // Missing WRITE_SECURE_SETTINGS on both -> GRANT.
        assertEquals(
            RebootStep.GRANT,
            nextRebootStep(
                RebootSetupStatus(
                    shizukuInstalled = true,
                    shizukuRunning = true,
                    appHasShizukuPermission = true,
                    shizukuHasWriteSecureSettings = false,
                    appHasWriteSecureSettings = false,
                    backendReachable = false,
                ),
            ),
        )

        // Everything ready -> OPEN_SHIZUKU_SETTINGS.
        assertEquals(
            RebootStep.OPEN_SHIZUKU_SETTINGS,
            nextRebootStep(
                RebootSetupStatus(
                    shizukuInstalled = true,
                    shizukuRunning = true,
                    appHasShizukuPermission = true,
                    shizukuHasWriteSecureSettings = true,
                    appHasWriteSecureSettings = true,
                    backendReachable = false,
                ),
            ),
        )
    }

    @Test
    fun `rebootStepHint maps every step to its string resource`() {
        assertEquals(R.string.reboot_hint_install_shizuku, rebootStepHint(RebootStep.INSTALL_SHIZUKU))
        assertEquals(R.string.reboot_hint_start_shizuku, rebootStepHint(RebootStep.START_SHIZUKU))
        assertEquals(R.string.reboot_hint_allow_shizuku, rebootStepHint(RebootStep.ALLOW_SHIZUKU_ACCESS))
        assertEquals(R.string.reboot_hint_grant, rebootStepHint(RebootStep.GRANT))
        assertEquals(R.string.reboot_hint_open_settings, rebootStepHint(RebootStep.OPEN_SHIZUKU_SETTINGS))
    }

    @Test
    fun `isAllowedTarget strictly whitelists self and Shizuku packages`() {
        assertTrue(SecureSettingsGrant.isAllowedTarget(selfPkg, selfPkg))
        assertTrue(SecureSettingsGrant.isAllowedTarget(SecureSettingsGrant.SHIZUKU_PKG, selfPkg))

        assertFalse(SecureSettingsGrant.isAllowedTarget("com.example.other", selfPkg))
        assertFalse(SecureSettingsGrant.isAllowedTarget(null, selfPkg))
        assertFalse(SecureSettingsGrant.isAllowedTarget(null, null))
        assertFalse(SecureSettingsGrant.isAllowedTarget("", selfPkg))
        assertFalse(SecureSettingsGrant.isAllowedTarget("", ""))
        assertFalse(SecureSettingsGrant.isAllowedTarget("moe.shizuku.privileged.api.evil", selfPkg))
        assertFalse(SecureSettingsGrant.isAllowedTarget("com.hilight.studio2", selfPkg))
        assertFalse(SecureSettingsGrant.isAllowedTarget("com.hilight.studio.evil", selfPkg))
        assertFalse(SecureSettingsGrant.isAllowedTarget("xcom.hilight.studio", selfPkg))
        assertEquals(
            "error: package not allowed",
            SecureSettingsGrant.run("com.example.other", selfPkg),
        )
    }

    @Test
    fun `command builds exact cmd package grant argv`() {
        assertArrayEquals(
            arrayOf(
                "/system/bin/cmd",
                "package",
                "grant",
                SecureSettingsGrant.SHIZUKU_PKG,
                "android.permission.WRITE_SECURE_SETTINGS",
            ),
            SecureSettingsGrant.command(SecureSettingsGrant.SHIZUKU_PKG),
        )
        assertArrayEquals(
            arrayOf(
                "/system/bin/cmd",
                "package",
                "grant",
                selfPkg,
                "android.permission.WRITE_SECURE_SETTINGS",
            ),
            SecureSettingsGrant.command(selfPkg),
        )
    }

    @Test
    fun `interpret handles ok, first error line, empty output, and 160-char cap`() {
        assertEquals("ok", SecureSettingsGrant.interpret(0, ""))
        assertEquals("ok", SecureSettingsGrant.interpret(0, "warning line\n"))
        assertEquals("ok", SecureSettingsGrant.interpret(0, null))

        assertEquals(
            "error: Operation not allowed",
            SecureSettingsGrant.interpret(1, "\n  \n  Operation not allowed  \nstack trace line"),
        )
        assertEquals("error: exit 255", SecureSettingsGrant.interpret(255, ""))
        assertEquals("error: exit 2", SecureSettingsGrant.interpret(2, "   \n\t\r\n  "))
        assertEquals("error: exit 1", SecureSettingsGrant.interpret(1, null))

        val longLine = "x".repeat(220)
        assertEquals(
            "error: " + "x".repeat(160),
            SecureSettingsGrant.interpret(1, "  $longLine\nsecond line"),
        )
    }

    @Test
    fun `describeGrantResult maps known and generic errors`() {
        assertEquals(GrantOutcome.Ok, describeGrantResult("ok"))
        assertEquals(
            GrantOutcome.Failed(R.string.reboot_err_not_connected, null),
            describeGrantResult("error: not connected"),
        )
        assertEquals(
            GrantOutcome.Failed(R.string.reboot_err_not_allowed, null),
            describeGrantResult("error: package not allowed"),
        )
        assertEquals(
            GrantOutcome.Failed(R.string.reboot_err_timeout, null),
            describeGrantResult("error: timed out"),
        )
        assertEquals(
            GrantOutcome.Failed(
                R.string.reboot_err_generic,
                "Unknown permission: android.permission.WRITE_SECURE_SETTINGS",
            ),
            describeGrantResult("error: Unknown permission: android.permission.WRITE_SECURE_SETTINGS"),
        )
        assertEquals(
            GrantOutcome.Failed(R.string.reboot_err_generic, "Package has not requested permission"),
            describeGrantResult("error: Package has not requested permission"),
        )
        assertEquals(
            GrantOutcome.Failed(R.string.reboot_err_generic, "not a changeable permission type"),
            describeGrantResult("error: not a changeable permission type"),
        )
        assertEquals(
            GrantOutcome.Failed(R.string.reboot_err_generic, "unknown"),
            describeGrantResult("error: "),
        )
    }

    @Test
    fun `grantAll grants Shizuku before self, skips granted ones, and stops on first error`() {
        val base = RebootSetupStatus(
            shizukuInstalled = true,
            shizukuRunning = true,
            appHasShizukuPermission = true,
            shizukuHasWriteSecureSettings = false,
            appHasWriteSecureSettings = false,
            backendReachable = true,
        )

        // Both missing -> grants Shizuku first, then self.
        val bothCalls = mutableListOf<String>()
        assertEquals(
            "ok",
            grantAll({ pkg -> bothCalls += pkg; "ok" }, selfPkg, base),
        )
        assertEquals(listOf(SecureSettingsGrant.SHIZUKU_PKG, selfPkg), bothCalls)

        // Failure on Shizuku stops immediately without calling self.
        val failFirstCalls = mutableListOf<String>()
        assertEquals(
            "error: not connected",
            grantAll({ pkg -> failFirstCalls += pkg; "error: not connected" }, selfPkg, base),
        )
        assertEquals(listOf(SecureSettingsGrant.SHIZUKU_PKG), failFirstCalls)

        // Failure on self returns self's error after granting Shizuku.
        val failSecondCalls = mutableListOf<String>()
        assertEquals(
            "error: timed out",
            grantAll(
                { pkg ->
                    failSecondCalls += pkg
                    if (pkg == SecureSettingsGrant.SHIZUKU_PKG) "ok" else "error: timed out"
                },
                selfPkg,
                base,
            ),
        )
        assertEquals(listOf(SecureSettingsGrant.SHIZUKU_PKG, selfPkg), failSecondCalls)

        // Shizuku already granted -> only grants self.
        val onlySelfCalls = mutableListOf<String>()
        assertEquals(
            "ok",
            grantAll(
                { pkg -> onlySelfCalls += pkg; "ok" },
                selfPkg,
                base.copy(shizukuHasWriteSecureSettings = true),
            ),
        )
        assertEquals(listOf(selfPkg), onlySelfCalls)

        // Self already granted -> only grants Shizuku.
        val onlyShizukuCalls = mutableListOf<String>()
        assertEquals(
            "ok",
            grantAll(
                { pkg -> onlyShizukuCalls += pkg; "ok" },
                selfPkg,
                base.copy(appHasWriteSecureSettings = true),
            ),
        )
        assertEquals(listOf(SecureSettingsGrant.SHIZUKU_PKG), onlyShizukuCalls)

        // Both already granted -> no grant calls made.
        val noneCalls = mutableListOf<String>()
        assertEquals(
            "ok",
            RebootSetup.grantAll(
                { pkg -> noneCalls += pkg; "ok" },
                selfPkg,
                base.copy(
                    shizukuHasWriteSecureSettings = true,
                    appHasWriteSecureSettings = true,
                ),
            ),
        )
        assertTrue(noneCalls.isEmpty())
    }

    @Test
    fun `shouldOfferMusicResume truth table`() {
        val bools = listOf(false, true)
        for (optedIn in bools) {
            for (wasRunning in bools) {
                for (musicActive in bools) {
                    for (shizukuConnected in bools) {
                        val expected = optedIn && wasRunning && !musicActive && shizukuConnected
                        assertEquals(
                            "optedIn=$optedIn wasRunning=$wasRunning " +
                                "musicActive=$musicActive shizukuConnected=$shizukuConnected",
                            expected,
                            shouldOfferMusicResume(
                                optedIn = optedIn,
                                wasRunning = wasRunning,
                                musicActive = musicActive,
                                shizukuConnected = shizukuConnected,
                            ),
                        )
                    }
                }
            }
        }
    }
}
