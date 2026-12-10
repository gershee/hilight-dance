package com.hilight.studio;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java helper for granting WRITE_SECURE_SETTINGS from the shell-UID user service.
 *
 * Strictly whitelisted to Shizuku and this app so the binder method can never be used as a general
 * permission granter.
 */
public final class SecureSettingsGrant {

    public static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    public static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";

    private static final long TIMEOUT_SECONDS = 10L;
    private static final int MAX_ERROR_CHARS = 160;
    private static final int MAX_OUTPUT_CHARS = 4096;

    private SecureSettingsGrant() {}

    /** True only when {@code pkg} exactly matches {@code selfPackage} or Shizuku. */
    public static boolean isAllowedTarget(String pkg, String selfPackage) {
        if (pkg == null || pkg.isEmpty()) return false;
        return SHIZUKU_PKG.equals(pkg)
                || (selfPackage != null && !selfPackage.isEmpty() && selfPackage.equals(pkg));
    }

    /** Command passed to ProcessBuilder to grant WRITE_SECURE_SETTINGS without invoking a shell. */
    public static String[] command(String pkg) {
        return new String[]{"/system/bin/cmd", "package", "grant", pkg, PERMISSION};
    }

    /** Translates the process exit code and combined output into "ok" or "error: <reason>". */
    public static String interpret(int exitCode, String output) {
        if (exitCode == 0) return "ok";
        if (output != null) {
            String[] lines = output.split("\\r?\\n");
            for (String raw : lines) {
                String trimmed = raw.trim();
                if (!trimmed.isEmpty()) {
                    if (trimmed.length() > MAX_ERROR_CHARS) {
                        trimmed = trimmed.substring(0, MAX_ERROR_CHARS);
                    }
                    return "error: " + trimmed;
                }
            }
        }
        return "error: exit " + exitCode;
    }

    /** Grants WRITE_SECURE_SETTINGS to {@code pkg} if allowed, waiting at most 10 seconds. */
    public static String run(String pkg, String selfPackage) {
        if (!isAllowedTarget(pkg, selfPackage)) {
            return "error: package not allowed";
        }
        Process process = null;
        try {
            process = new ProcessBuilder(command(pkg))
                    .redirectErrorStream(true)
                    .start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }
            final Process running = process;
            final StringBuffer output = new StringBuffer();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[512];
                    int n;
                    while ((n = br.read(buf)) != -1) {
                        if (output.length() < MAX_OUTPUT_CHARS) {
                            int keep = Math.min(n, MAX_OUTPUT_CHARS - output.length());
                            output.append(buf, 0, keep);
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "hilight-grant-read");
            reader.setDaemon(true);
            reader.start();

            boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                reader.join(500L);
                return "error: timed out";
            }
            reader.join(1_000L);
            return interpret(process.exitValue(), output.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            String msg = e.getMessage();
            return "error: " + (msg != null && !msg.isEmpty() ? msg : "interrupted");
        } catch (Exception e) {
            if (process != null) process.destroyForcibly();
            String msg = e.getMessage();
            return "error: " + (msg != null && !msg.isEmpty() ? msg : e.getClass().getSimpleName());
        }
    }
}
