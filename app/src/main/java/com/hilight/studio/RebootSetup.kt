package com.hilight.studio

import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.StringRes

data class RebootSetupStatus(
    val shizukuInstalled: Boolean,
    val shizukuRunning: Boolean,
    val appHasShizukuPermission: Boolean,
    val shizukuHasWriteSecureSettings: Boolean,
    val appHasWriteSecureSettings: Boolean,
    val backendReachable: Boolean,
)

enum class RebootStep {
    INSTALL_SHIZUKU,
    START_SHIZUKU,
    ALLOW_SHIZUKU_ACCESS,
    GRANT,
    OPEN_SHIZUKU_SETTINGS,
}

fun nextRebootStep(s: RebootSetupStatus): RebootStep = when {
    !s.shizukuInstalled -> RebootStep.INSTALL_SHIZUKU
    !s.shizukuRunning -> RebootStep.START_SHIZUKU
    !s.appHasShizukuPermission -> RebootStep.ALLOW_SHIZUKU_ACCESS
    !s.shizukuHasWriteSecureSettings || !s.appHasWriteSecureSettings -> RebootStep.GRANT
    else -> RebootStep.OPEN_SHIZUKU_SETTINGS
}

@StringRes
fun rebootStepHint(step: RebootStep): Int = when (step) {
    RebootStep.INSTALL_SHIZUKU -> R.string.reboot_hint_install_shizuku
    RebootStep.START_SHIZUKU -> R.string.reboot_hint_start_shizuku
    RebootStep.ALLOW_SHIZUKU_ACCESS -> R.string.reboot_hint_allow_shizuku
    RebootStep.GRANT -> R.string.reboot_hint_grant
    RebootStep.OPEN_SHIZUKU_SETTINGS -> R.string.reboot_hint_open_settings
}

sealed interface GrantOutcome {
    object Ok : GrantOutcome
    data class Failed(@StringRes val res: Int, val detail: String?) : GrantOutcome
}

fun describeGrantResult(result: String): GrantOutcome {
    val trimmed = result.trim()
    if (trimmed == "ok") return GrantOutcome.Ok
    val lower = trimmed.lowercase()
    return when {
        "not connected" in lower -> GrantOutcome.Failed(R.string.reboot_err_not_connected, null)
        "not allowed" in lower -> GrantOutcome.Failed(R.string.reboot_err_not_allowed, null)
        "timed out" in lower -> GrantOutcome.Failed(R.string.reboot_err_timeout, null)
        else -> {
            val detail = trimmed
                .removePrefix("error:")
                .trim()
                .ifEmpty { "unknown" }
            GrantOutcome.Failed(R.string.reboot_err_generic, detail)
        }
    }
}

/**
 * Grants WRITE_SECURE_SETTINGS to Shizuku first, then to this app, skipping whichever already has
 * it and stopping at the first error. Blocking — call on a background thread.
 */
fun grantAll(
    grant: (String) -> String,
    selfPackage: String,
    status: RebootSetupStatus,
): String {
    if (!status.shizukuHasWriteSecureSettings) {
        val shizukuResult = grant(SecureSettingsGrant.SHIZUKU_PKG)
        if (shizukuResult != "ok") return shizukuResult
    }
    if (!status.appHasWriteSecureSettings) {
        val appResult = grant(selfPackage)
        if (appResult != "ok") return appResult
    }
    return "ok"
}

object RebootSetup {
    fun grantAll(
        grant: (String) -> String,
        selfPackage: String,
        status: RebootSetupStatus,
    ): String = com.hilight.studio.grantAll(grant, selfPackage, status)
}

internal fun shouldOfferMusicResume(
    optedIn: Boolean,
    wasRunning: Boolean,
    musicActive: Boolean,
    shizukuConnected: Boolean,
): Boolean = optedIn && wasRunning && !musicActive && shizukuConnected

object RebootSetupChecker {
    fun read(
        ctx: Context,
        shizuku: ShizukuBackend,
        backendReachable: Boolean,
    ): RebootSetupStatus {
        val installed = shizuku.isInstalled()
        val running = shizuku.binderPresent()
        val hasShizukuPerm = running && shizuku.hasShizukuPermission()
        val shizukuWss = installed && runCatching {
            ctx.packageManager.checkPermission(
                SecureSettingsGrant.PERMISSION,
                SecureSettingsGrant.SHIZUKU_PKG,
            ) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val appWss = runCatching {
            ctx.checkSelfPermission(SecureSettingsGrant.PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return RebootSetupStatus(
            shizukuInstalled = installed,
            shizukuRunning = running,
            appHasShizukuPermission = hasShizukuPerm,
            shizukuHasWriteSecureSettings = shizukuWss,
            appHasWriteSecureSettings = appWss,
            backendReachable = backendReachable,
        )
    }
}
