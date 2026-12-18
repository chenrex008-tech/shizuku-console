package com.example.shizukuconsole;

import android.system.ErrnoException;
import android.system.Os;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Persistent loopback bridge hosted inside the Shizuku UserService process.
 * It runs as uid 2000 (shell) on unrooted devices and uid 0 when Shizuku is root.
 */
public class BridgeServer {
    private static final int MAX_OUTPUT_BYTES = 128 * 1024;
    private static final int MAX_TIMEOUT_MS = 600_000;
    private static final int MAX_HEADER_BYTES = 1024 * 1024;
    private static final int MAX_UPLOAD_BYTES = 64 * 1024 * 1024;
    private static final int UPLOAD_CHUNK_BYTES = 256 * 1024;
    private static final String META_DIR = "DSH-Go";
    private static final String META_NAME = "shizuku-bridge.json";

    private final String token;
    private final int preferredPort;
    private final String packageName;

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService executor;
    private int port;

    public BridgeServer(String token, int preferredPort, String packageName) {
        this.token = token;
        this.preferredPort = preferredPort;
        this.packageName = packageName;
    }

    public boolean isRunning() {
        return running;
    }

    public synchronized String start() {
        try {
            if (running) {
                return statusJson().toString();
            }
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            try {
                socket.bind(new InetSocketAddress(
                        InetAddress.getByName("127.0.0.1"), preferredPort));
            } catch (IOException bindError) {
                socket.close();
                socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            }
            serverSocket = socket;
            port = socket.getLocalPort();
            running = true;
            executor = Executors.newCachedThreadPool();
            acceptThread = new Thread(this::acceptLoop, "shizuku-bridge-accept");
            acceptThread.start();

            boolean metadataWritten = writeMetadata();
            JSONObject result = statusJson();
            result.put("metadataWritten", metadataWritten);
            return result.toString();
        } catch (Throwable t) {
            running = false;
            return error("start failed: " + t).toString();
        }
    }

    public synchronized String stop() {
        boolean wasRunning = running;
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        port = 0;
        JSONObject result = new JSONObject();
        try {
            result.put("ok", true);
            result.put("wasRunning", wasRunning);
        } catch (Throwable ignored) {
        }
        return result.toString();
    }

    public JSONObject statusJson() {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", true);
            result.put("service", "shizuku-bridge");
            result.put("port", port);
            result.put("uid", android.os.Process.myUid());
            result.put("bound", true);
            result.put("shizukuUid", android.os.Process.myUid());
            result.put("shizukuAlive", true);
            result.put("shizukuPermission", true);
            result.put("lastError", "");
        } catch (Throwable ignored) {
        }
        return result;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                ExecutorService pool = executor;
                if (pool != null) {
                    pool.execute(() -> handleClient(client));
                } else {
                    client.close();
                }
            } catch (IOException ignored) {
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(300_000);
            DataInputStream input = new DataInputStream(
                    new BufferedInputStream(client.getInputStream()));
            DataOutputStream output = new DataOutputStream(
                    new BufferedOutputStream(client.getOutputStream()));

            int headerLength;
            try {
                headerLength = input.readInt();
            } catch (Exception e) {
                return;
            }
            if (headerLength <= 0 || headerLength > MAX_HEADER_BYTES) {
                writeResponse(output, error("bad header length"));
                return;
            }
            byte[] headerBytes = new byte[headerLength];
            input.readFully(headerBytes);
            JSONObject request = new JSONObject(
                    new String(headerBytes, StandardCharsets.UTF_8));

            if (!validToken(request.optString("token", ""))) {
                writeResponse(output, error("bad token"));
                return;
            }

            String operation = request.optString("op", "");
            JSONObject response;
            if ("ping".equals(operation) || "status".equals(operation)) {
                response = statusJson();
            } else if ("exec".equals(operation)) {
                response = runCommand(
                        request.optString("command", ""),
                        request.optInt("timeoutMs", 60_000));
            } else if ("upload".equals(operation)) {
                response = handleUpload(request, input);
            } else {
                response = error("unknown op: " + operation);
            }
            writeResponse(output, response);
        } catch (Throwable ignored) {
        }
    }

    private JSONObject runCommand(String command, int requestedTimeout) {
        final int timeout = Math.max(100, Math.min(requestedTimeout, MAX_TIMEOUT_MS));
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true)
                    .start();
            final Process runningProcess = process;
            final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            final AtomicBoolean truncated = new AtomicBoolean(false);
            Thread reader = new Thread(() -> {
                byte[] chunk = new byte[8192];
                try (InputStream in = runningProcess.getInputStream()) {
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        synchronized (buffer) {
                            int remain = MAX_OUTPUT_BYTES - buffer.size();
                            if (remain > 0) {
                                buffer.write(chunk, 0, Math.min(n, remain));
                            }
                            if (n > remain) {
                                truncated.set(true);
                            }
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "shizuku-bridge-reader");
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
            JSONObject response = new JSONObject();
            response.put("ok", true);
            response.put("uid", android.os.Process.myUid());
            response.put("exit", exit);
            response.put("timedOut", !finished);
            response.put("truncated", truncated.get());
            response.put("timeoutMs", timeout);
            response.put("output", output);
            return response;
        } catch (Throwable t) {
            return error("exec failed: " + t);
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    private JSONObject handleUpload(JSONObject request, DataInputStream input) {
        String path = request.optString("path", "");
        int mode = request.optInt("mode", 0755);
        long size = request.optLong("size", -1);
        if (path.isEmpty()) {
            return error("upload path is empty");
        }
        if (size < 0 || size > MAX_UPLOAD_BYTES) {
            return error("bad upload size");
        }
        try {
            String canonical = new File(path).getCanonicalPath();
            if (!isAllowedPath(canonical)) {
                return error("path not allowed: " + canonical);
            }
            File parent = new File(canonical).getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return error("mkdirs failed: " + parent);
            }
            byte[] buffer = new byte[UPLOAD_CHUNK_BYTES];
            long remaining = size;
            try (FileOutputStream output = new FileOutputStream(canonical, false)) {
                while (remaining > 0) {
                    int want = (int) Math.min(buffer.length, remaining);
                    input.readFully(buffer, 0, want);
                    output.write(buffer, 0, want);
                    remaining -= want;
                }
                output.flush();
            }
            if (mode != 0) {
                try {
                    Os.chmod(canonical, mode);
                } catch (ErrnoException e) {
                    return error("chmod failed: " + e.getMessage());
                }
            }
            JSONObject response = new JSONObject();
            response.put("ok", true);
            response.put("path", path);
            response.put("bytes", size);
            response.put("mode", mode);
            response.put("uid", android.os.Process.myUid());
            return response;
        } catch (Throwable t) {
            return error("upload failed: " + t);
        }
    }

    private static boolean isAllowedPath(String canonical) {
        return canonical.equals("/data/local/tmp")
                || canonical.startsWith("/data/local/tmp/")
                || canonical.startsWith("/sdcard/")
                || canonical.startsWith("/storage/emulated/0/");
    }

    private boolean validToken(String candidate) {
        try {
            byte[] expected = token.getBytes(StandardCharsets.UTF_8);
            byte[] actual = candidate.getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(expected, actual);
        } catch (Throwable t) {
            return false;
        }
    }

    private void writeResponse(DataOutputStream output, JSONObject response) {
        try {
            byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
            output.writeInt(bytes.length);
            output.write(bytes);
            output.flush();
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject error(String message) {
        JSONObject object = new JSONObject();
        try {
            object.put("ok", false);
            object.put("error", message);
        } catch (Throwable ignored) {
        }
        return object;
    }

    private boolean writeMetadata() {
        try {
            JSONObject metadata = new JSONObject();
            metadata.put("port", port);
            metadata.put("token", token);
            metadata.put("package", packageName);
            metadata.put("pid", android.os.Process.myPid());
            metadata.put("transport", "tcp-loopback");
            metadata.put("updatedAt", System.currentTimeMillis());
            byte[] bytes = metadata.toString(2).getBytes(StandardCharsets.UTF_8);
            File[] directories = new File[]{
                    new File("/sdcard/Download", META_DIR),
                    new File("/storage/emulated/0/Download", META_DIR)
            };
            for (File directory : directories) {
                try {
                    if (!directory.exists() && !directory.mkdirs()) {
                        continue;
                    }
                    File file = new File(directory, META_NAME);
                    try (FileOutputStream output = new FileOutputStream(file)) {
                        output.write(bytes);
                    }
                    return true;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
