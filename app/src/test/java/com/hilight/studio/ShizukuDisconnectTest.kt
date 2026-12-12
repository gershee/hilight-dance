package com.hilight.studio

import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.RemoteException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuDisconnectTest {

    @Test
    fun `shizukuPermission treats binder and state exceptions as unavailable`() {
        assertEquals(ShizukuPermission.GRANTED, shizukuPermission { PackageManager.PERMISSION_GRANTED })
        assertEquals(ShizukuPermission.DENIED, shizukuPermission { PackageManager.PERMISSION_DENIED })
        assertEquals(ShizukuPermission.UNAVAILABLE, shizukuPermission { throw IllegalStateException("Not an attached client") })
        assertEquals(ShizukuPermission.UNAVAILABLE, shizukuPermission { throw SecurityException("permission denied") })
        assertEquals(ShizukuPermission.UNAVAILABLE, shizukuPermission { throw DeadObjectException() })
        assertEquals(ShizukuPermission.UNAVAILABLE, shizukuPermission { throw RemoteException("binder died") })
    }

    @Test
    fun `shizukuSafeCall catches disconnect exceptions without crashing`() {
        val caught = mutableListOf<Throwable>()
        assertNull(shizukuSafeCall(onFailure = { caught += it }) { throw DeadObjectException() })
        assertNull(shizukuSafeCall(onFailure = { caught += it }) { throw RemoteException("gone") })
        assertNull(shizukuSafeCall(onFailure = { caught += it }) { throw IllegalStateException("unattached") })
        assertEquals(3, caught.size)
        assertTrue(caught.all(::isShizukuDisconnectError))
        assertFalse(isShizukuDisconnectError(IllegalArgumentException("bad arg")))
        assertEquals(42, shizukuSafeCall { 42 })
    }

    @Test
    fun `shizuku stopped error code maps to stopped token and survives diagnostics allowlist`() {
        assertEquals("stopped", shizukuErrorCode(R.string.shizuku_error_stopped))
        val formatted = RendererDiagnostics.format(
            status = HelperStatus(alive = false),
            selectedTransport = Transport.AUTO,
            activeTransport = Transport.SHIZUKU,
            appVersionName = "1.0.19-dance.5",
            appVersionCode = 26,
            deviceModel = "Pixel 11 Pro",
            buildId = "BP4A",
            sdkInt = 37,
            capturedAtEpochMs = 100L,
            capturedAtElapsedRealtimeMs = 100L,
            shizuku = ShizukuConnectionDiagnostics(
                state = ShizukuBackend.State.NOT_RUNNING,
                installed = true,
                managerAlive = false,
                serverVersion = -1,
                permission = "unknown",
                fenced = false,
                error = shizukuErrorCode(R.string.shizuku_error_stopped),
            ),
        )
        assertEquals("stopped", JSONObject(formatted).getJSONObject("shizuku").getString("error"))
    }

    @Test
    fun `music stops cleanly when Shizuku disconnects while driving Music Mode`() {
        assertTrue(
            shouldStopMusicOnShizukuLoss(
                musicActive = true,
                drivingTransport = Transport.SHIZUKU,
                activeTransport = Transport.SHIZUKU,
                shizukuState = ShizukuBackend.State.NOT_RUNNING,
                rendererConnected = false,
            )
        )
        assertTrue(
            shouldStopMusicOnShizukuLoss(
                musicActive = true,
                drivingTransport = Transport.SHIZUKU,
                activeTransport = Transport.SHIZUKU,
                shizukuState = ShizukuBackend.State.FAILED,
                rendererConnected = false,
            )
        )
        // Still connecting or connected -> keep running.
        assertFalse(
            shouldStopMusicOnShizukuLoss(
                musicActive = true,
                drivingTransport = Transport.SHIZUKU,
                activeTransport = Transport.SHIZUKU,
                shizukuState = ShizukuBackend.State.CONNECTING,
                rendererConnected = false,
            )
        )
        // Fallback renderer already took over cleanly -> do not stop.
        assertFalse(
            shouldStopMusicOnShizukuLoss(
                musicActive = true,
                drivingTransport = Transport.SHIZUKU,
                activeTransport = Transport.ADB,
                shizukuState = ShizukuBackend.State.NOT_RUNNING,
                rendererConnected = true,
            )
        )
        // Driving ADB -> Shizuku loss does not affect it.
        assertFalse(
            shouldStopMusicOnShizukuLoss(
                musicActive = true,
                drivingTransport = Transport.ADB,
                activeTransport = Transport.ADB,
                shizukuState = ShizukuBackend.State.NOT_RUNNING,
                rendererConnected = true,
            )
        )
        // Inactive music -> never stop.
        assertFalse(
            shouldStopMusicOnShizukuLoss(
                musicActive = false,
                drivingTransport = Transport.SHIZUKU,
                activeTransport = Transport.SHIZUKU,
                shizukuState = ShizukuBackend.State.NOT_RUNNING,
                rendererConnected = false,
            )
        )
    }

    @Test
    fun `disconnect cancels queued reconnect and tracks exact exit`() {
        val pending = ArrayDeque<() -> Unit>()
        val reconnect = ShizukuReconnectQueue { pending.addLast(it) }
        var ran = 0
        reconnect.schedule { ran++ }
        assertTrue(reconnect.cancel())
        while (pending.isNotEmpty()) pending.removeFirst().invoke()
        assertEquals(0, ran)
        assertFalse(canCompleteTrackedShizukuExit("binderA", emptySet(), emptySet()))
        assertTrue(canCompleteTrackedShizukuExit("binderA", setOf("binderA"), emptySet()))
    }
}
