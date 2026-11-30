package com.simtool.manager;

import android.content.pm.PackageManager;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * Optional Shizuku backend: runs shell commands with the identity of the Shizuku server
 * (ADB mode = shell UID 2000, root mode = UID 0). Used when su is unavailable.
 * Every method is safe to call when Shizuku is not installed or not running.
 */
public final class ShizukuShell {

    public static final int REQUEST_CODE = 7001;

    private ShizukuShell() {}

    /** Shizuku server is running and its binder was delivered to this app. */
    public static boolean isBinderAlive() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Binder alive and this app has been granted Shizuku permission. */
    public static boolean isReady() {
        try {
            return Shizuku.pingBinder() && !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean needsPermission() {
        return isBinderAlive() && !isReady();
    }

    public static void requestPermission() {
        try {
            if (isBinderAlive() && !Shizuku.isPreV11()) {
                Shizuku.requestPermission(REQUEST_CODE);
            }
        } catch (Throwable ignored) {
        }
    }

    /** "shell", "root" or the numeric UID of the Shizuku server; empty when unavailable. */
    public static String describeIdentity() {
        try {
            if (!Shizuku.pingBinder()) return "";
            int uid = Shizuku.getUid();
            if (uid == 0) return "root";
            if (uid == 2000) return "shell";
            return "uid " + uid;
        } catch (Throwable t) {
            return "";
        }
    }

    public static ShellExecutor.Result run(String script, int timeoutSec) {
        if (!isReady()) {
            return new ShellExecutor.Result(-1, "", "Shizuku 未运行或未授权");
        }
        ShizukuRemoteProcess process = null;
        try {
            // Shizuku 13 made newProcess private; reflection is the documented workaround.
            Method m = Shizuku.class.getDeclaredMethod("newProcess",
                    String[].class, String[].class, String.class);
            m.setAccessible(true);
            process = (ShizukuRemoteProcess) m.invoke(null,
                    new String[]{"sh", "-c", script}, null, null);

            StringBuilder outBuf = new StringBuilder();
            StringBuilder errBuf = new StringBuilder();
            Thread outThread = ShellExecutor.readStreamAsync(process.getInputStream(), outBuf);
            Thread errThread = ShellExecutor.readStreamAsync(process.getErrorStream(), errBuf);

            boolean finished = process.waitForTimeout(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                return new ShellExecutor.Result(-1, outBuf.toString(),
                        "Command timed out after " + timeoutSec + "s");
            }
            outThread.join(1000);
            errThread.join(1000);
            return new ShellExecutor.Result(process.exitValue(), outBuf.toString(), errBuf.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ShellExecutor.Result(-1, "", "InterruptedException");
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            return new ShellExecutor.Result(-1, "", "Shizuku: " + c.getClass().getSimpleName() + ": " + c.getMessage());
        } finally {
            if (process != null) {
                try { process.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
}
