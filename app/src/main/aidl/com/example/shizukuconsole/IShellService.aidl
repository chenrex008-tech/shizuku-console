package com.example.shizukuconsole;

interface IShellService {
    // Transaction ID reserved by the Shizuku server for destroying a UserService.
    void destroy() = 16777114;

    int getUid() = 1;

    String exec(String command, int timeoutMs) = 2;

    // Writes base64-free binary chunks into /data/local/tmp or /sdcard.
    // Returns "ok" or "error: ...".
    String writeFileChunk(String path, in byte[] data, boolean append, int mode) = 3;

    // Returns a JSON object: {ok, uid, exit, timedOut, truncated, timeoutMs, output}
    String execJson(String command, int timeoutMs) = 4;

    // Starts the persistent loopback bridge inside the shell/root UserService process.
    String startBridge(String token, int port, String packageName) = 5;

    String stopBridge() = 6;
}
