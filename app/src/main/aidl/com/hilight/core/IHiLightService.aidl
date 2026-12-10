package com.hilight.core;

/** Binder API of the Shizuku-hosted user service. */
interface IHiLightService {
    /** Shizuku calls this well-known transaction when it tears the service down. */
    void destroy() = 16777114;

    /** Replaces the full state document (same JSON the adb host reads from state.json). */
    void setState(String json) = 1;

    /** Status document: pid, uid, ledCount, session, priority, mode. */
    String status() = 2;

    /** Number of addressable HiLight LEDs the service found. */
    int ledCount() = 3;

    /**
     * Stops only the release-acknowledged adb helper whose PID and renderer instance both match.
     * An empty instance is the legacy exact-PID/cmdline upgrade path. No other helper is signalled;
     * if one remains, takeover fails closed instead of trusting or terminating the other identity.
     */
    boolean stopAdbRenderers(int expectedPid, String expectedRendererInstanceId) = 4;

    /**
     * Music Mode: one ready-made frame of ARGB colours, at most 30 a second. One-way so the app's
     * audio thread never waits on the renderer; latest wins. Shown only while the state document's
     * ambient config is in "music" mode, and always through the renderer's safety guard.
     */
    oneway void pushMusicFrame(in int[] colors) = 5;

    /**
     * Grants android.permission.WRITE_SECURE_SETTINGS to a whitelisted package (Shizuku or this
     * app) via `cmd package grant`. Synchronous (runs as the shell UID); returns "ok" on success
     * or "error: <short reason>" on failure.
     */
    String grantSecureSettings(String packageName) = 6;
}
