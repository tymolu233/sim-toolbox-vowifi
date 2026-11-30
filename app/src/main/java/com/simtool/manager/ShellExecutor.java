package com.simtool.manager;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Executes sh/su commands synchronously with timeout protection.
 * Callers must invoke methods on a background thread.
 */
public final class ShellExecutor {

    public static final class Result {
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public Result(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }

        public boolean isSuccess() {
            return exitCode == 0;
        }

        public String combined() {
            String out = stdout.trim();
            String err = stderr.trim();
            if (out.isEmpty()) return err;
            if (err.isEmpty()) return out;
            return out + "\n" + err;
        }
    }

    private ShellExecutor() {}

    public static boolean isRootAvailable() {
        Result res = runSu("id", 5);
        return res.isSuccess() && res.stdout.contains("uid=0");
    }

    public static Result runSu(String script, int timeoutSec) {
        return run("su", script, timeoutSec);
    }

    public static Result runSh(String script, int timeoutSec) {
        return run("sh", script, timeoutSec);
    }

    private static Result run(String binary, String script, int timeoutSec) {
        Process process = null;
        try {
            try {
                process = new ProcessBuilder(binary).start();
            } catch (IOException e) {
                // No su binary: fall back to Shizuku when it is running and authorized.
                if ("su".equals(binary) && ShizukuShell.isReady()) {
                    return ShizukuShell.run(script, timeoutSec);
                }
                throw e;
            }
            try (BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8))) {
                writer.write(script);
                writer.newLine();
                writer.write("exit");
                writer.newLine();
                writer.flush();
            }

            StringBuilder outBuf = new StringBuilder();
            StringBuilder errBuf = new StringBuilder();
            Thread outThread = readStreamAsync(process.getInputStream(), outBuf);
            Thread errThread = readStreamAsync(process.getErrorStream(), errBuf);

            boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new Result(-1, outBuf.toString(), "Command timed out after " + timeoutSec + "s");
            }

            outThread.join(1000);
            errThread.join(1000);
            return new Result(process.exitValue(), outBuf.toString(), errBuf.toString());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new Result(-1, "", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    static Thread readStreamAsync(InputStream stream, StringBuilder target) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                char[] buf = new char[2048];
                int read;
                while ((read = reader.read(buf)) != -1) {
                    target.append(buf, 0, read);
                }
            } catch (IOException ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }
}
