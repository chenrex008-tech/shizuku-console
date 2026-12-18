package com.example.shizukuconsole;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Runs inside a process started by Shizuku.
 * Its Linux UID is 2000 (shell) when Shizuku was started with ADB,
 * or 0 (root) when Shizuku was started with root.
 */
public class ShizukuShellService extends IShellService.Stub {
    private static final int MAX_OUTPUT_BYTES = 128 * 1024;
    private static final int MAX_TIMEOUT_MS = 600_000;
    private static final Object FILE_LOCK = new Object();
    private BridgeServer bridgeServer;

    public ShizukuShellService() {
        super();
    }

    @SuppressWarnings("unused")
    public ShizukuShellService(Context context) {
        super();
    }

    @Override
    public int getUid() {
        return android.os.Process.myUid();
    }

    @Override
    public String exec(String command, int timeoutMs) {
        ExecResult result = runCommand(command, timeoutMs);
        StringBuilder text = new StringBuilder(result.output.length() + 64);
        text.append("uid=").append(android.os.Process.myUid());
        if (result.timedOut) {
            text.append(" timeout=").append(result.timeoutMs).append("ms");
        } else {
            text.append(" exit=").append(result.exitCode);
        }
        if (result.truncated) {
            text.append(" [输出已截断]");
        }
        text.append('\n');
        if (!result.output.isEmpty()) {
            text.append(result.output);
            if (result.output.charAt(result.output.length() - 1) != '\n') {
                text.append('\n');
            }
        }
        return text.toString();
    }

    @Override
    public String execJson(String command, int timeoutMs) {
        ExecResult result = runCommand(command, timeoutMs);
        try {
            JSONObject object = new JSONObject();
            object.put("ok", true);
            object.put("uid", android.os.Process.myUid());
            object.put("exit", result.exitCode);
            object.put("timedOut", result.timedOut);
            object.put("truncated", result.truncated);
            object.put("timeoutMs", result.timeoutMs);
            object.put("output", result.output);
            return object.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    private ExecResult runCommand(String command, int timeoutMs) {
        final int timeout = Math.max(100, Math.min(timeoutMs, MAX_TIMEOUT_MS));
        final int maxBytes = MAX_OUTPUT_BYTES;
        Process process = null;

        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();

            final Process running = process;
            final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            final boolean[] truncated = {false};

            Thread reader = new Thread(() -> {
                byte[] chunk = new byte[8192];
                try (InputStream in = running.getInputStream()) {
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        synchronized (buffer) {
                            int remain = maxBytes - buffer.size();
                            if (remain > 0) {
                                buffer.write(chunk, 0, Math.min(n, remain));
                            }
                            if (n > remain) {
                                truncated[0] = true;
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "shizuku-console-reader");
            reader.setDaemon(true);
            reader.start();

            boolean finished = process.waitFor(timeout, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            }
            reader.join(1000);

            String output;
            synchronized (buffer) {
                output = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
            }

            int exit = -1;
            if (finished) {
                try {
                    exit = process.exitValue();
                } catch (IllegalThreadStateException ignored) {
                }
            }
            return new ExecResult(exit, !finished, truncated[0], output, timeout);
        } catch (Throwable t) {
            return new ExecResult(-1, false, false, "exec 失败：" + t + "\n", timeout);
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    @Override
    public String writeFileChunk(String path, byte[] data, boolean append, int mode) {
        if (path == null || data == null) {
            return "error: path or data is null";
        }
        synchronized (FILE_LOCK) {
            try {
                File file = new File(path);
                String canonical = file.getCanonicalPath();
                if (!isAllowedPath(canonical)) {
                    return "error: path not allowed: " + canonical;
                }
                File parent = new File(canonical).getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    return "error: mkdirs failed: " + parent;
                }
                try (FileOutputStream output = new FileOutputStream(canonical, append)) {
                    if (data.length > 0) {
                        output.write(data);
                    }
                    output.flush();
                }
                if (mode != 0) {
                    try {
                        Os.chmod(canonical, mode);
                    } catch (ErrnoException e) {
                        return "error: chmod failed: " + e.getMessage();
                    }
                }
                return "ok";
            } catch (Throwable t) {
                return "error: " + t;
            }
        }
    }

    @Override
    public synchronized String startBridge(String token, int port, String packageName) {
        if (bridgeServer != null && bridgeServer.isRunning()) {
            return bridgeServer.statusJson().toString();
        }
        bridgeServer = new BridgeServer(token, port, packageName);
        return bridgeServer.start();
    }

    @Override
    public synchronized String stopBridge() {
        if (bridgeServer == null) {
            return "{\"ok\":true,\"wasRunning\":false}";
        }
        String result = bridgeServer.stop();
        bridgeServer = null;
        return result;
    }

    private static boolean isAllowedPath(String canonical) {
        return canonical.equals("/data/local/tmp")
                || canonical.startsWith("/data/local/tmp/")
                || canonical.startsWith("/sdcard/")
                || canonical.startsWith("/storage/emulated/0/");
    }

    @Override
    public void destroy() {
        try {
            if (bridgeServer != null) {
                bridgeServer.stop();
            }
        } catch (Throwable ignored) {
        }
        System.exit(0);
    }

    private static final class ExecResult {
        final int exitCode;
        final boolean timedOut;
        final boolean truncated;
        final String output;
        final int timeoutMs;

        ExecResult(int exitCode, boolean timedOut, boolean truncated, String output, int timeoutMs) {
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.truncated = truncated;
            this.output = output;
            this.timeoutMs = timeoutMs;
        }
    }
}
