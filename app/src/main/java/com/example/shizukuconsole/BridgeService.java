package com.example.shizukuconsole;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.IBinder;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;

import rikka.shizuku.Shizuku;

/**
 * App-side lifecycle manager.
 *
 * The actual TCP listener lives inside the Shizuku UserService (shell/root UID),
 * so it keeps running even when the Android app process is frozen in background.
 */
public class BridgeService extends Service {
    private static final String TAG = "ShizukuBridge";
    private static final String CHANNEL_ID = "shizuku_bridge";
    private static final int NOTIFICATION_ID = 2001;
    private static final String PREFS = "shizuku_bridge";
    private static final String KEY_TOKEN = "token";

    public static final int DEFAULT_PORT = 23457;
    public static final String META_DIR = "DSH-Go";
    public static final String META_NAME = "shizuku-bridge.json";
    public static final String ACTION_STOP =
            "com.example.shizukuconsole.action.STOP_BRIDGE";

    private static volatile boolean running;
    private static volatile int listenPort;
    private static volatile String lastError = "";

    private String token;
    private volatile IShellService shellService;
    private volatile boolean bindingRequested;
    private volatile boolean bridgeStartRequested;
    private volatile boolean keepAliveApplied;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () -> {
        bindIfPossible();
    };

    private final Shizuku.OnBinderDeadListener binderDeadListener = () -> {
        shellService = null;
        bindingRequested = false;
        bridgeStartRequested = false;
        running = false;
        lastError = "Shizuku binder died";
    };

    private final Shizuku.OnRequestPermissionResultListener permissionResultListener =
            (requestCode, grantResult) -> {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindIfPossible();
                }
            };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            bindingRequested = false;
            if (binder != null && binder.pingBinder()) {
                shellService = IShellService.Stub.asInterface(binder);
                lastError = "";
                Log.i(TAG, "Shizuku UserService connected");
                applyKeepAliveSettings();
                ensureBridgeStarted();
            } else {
                shellService = null;
                lastError = "Shizuku returned an invalid UserService binder";
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shellService = null;
            bindingRequested = false;
            bridgeStartRequested = false;
            running = false;
            lastError = "Shizuku UserService disconnected";
        }
    };

    private final Shizuku.UserServiceArgs userServiceArgs =
            new Shizuku.UserServiceArgs(
                    new ComponentName(BuildConfig.APPLICATION_ID, ShizukuShellService.class.getName()))
                    .daemon(true)
                    .processNameSuffix("shell")
                    .debuggable(BuildConfig.DEBUG)
                    .version(BuildConfig.VERSION_CODE);

    public static boolean isRunning() {
        return running;
    }

    public static int getListenPort() {
        return listenPort;
    }

    public static String getLastError() {
        return lastError;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        loadToken();
        createNotificationChannel();
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        Shizuku.addRequestPermissionResultListener(permissionResultListener);
        bindIfPossible();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopRemoteBridge();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForegroundCompat();
        if (shellService != null) {
            applyKeepAliveSettings();
            ensureBridgeStarted();
        } else {
            bindIfPossible();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        listenPort = 0;
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        Shizuku.removeRequestPermissionResultListener(permissionResultListener);
        try {
            if (shellService != null || bindingRequested) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, false);
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private void loadToken() {
        SharedPreferences preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        token = preferences.getString(KEY_TOKEN, null);
        if (token == null || token.length() < 32) {
            byte[] random = new byte[24];
            new SecureRandom().nextBytes(random);
            StringBuilder builder = new StringBuilder(random.length * 2);
            for (byte value : random) {
                builder.append(String.format(Locale.US, "%02x", value & 0xff));
            }
            token = builder.toString();
            preferences.edit().putString(KEY_TOKEN, token).apply();
        }
    }

    private boolean hasPermission() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void bindIfPossible() {
        if (shellService != null || bindingRequested) {
            return;
        }
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11() || Shizuku.getVersion() < 10) {
                return;
            }
            if (!hasPermission()) {
                return;
            }
            bindingRequested = true;
            Shizuku.bindUserService(userServiceArgs, serviceConnection);
        } catch (Throwable t) {
            bindingRequested = false;
            lastError = "bind failed: " + t;
            Log.w(TAG, "bind failed", t);
        }
    }

    private void ensureBridgeStarted() {
        IShellService service = shellService;
        if (service == null || bridgeStartRequested) {
            return;
        }
        bridgeStartRequested = true;
        new Thread(() -> {
            try {
                String raw = service.startBridge(token, DEFAULT_PORT, getPackageName());
                JSONObject response = new JSONObject(raw);
                if (!response.optBoolean("ok", false)) {
                    throw new IllegalStateException(response.optString("error", raw));
                }
                listenPort = response.optInt("port", DEFAULT_PORT);
                running = true;
                lastError = "";
                if (!response.optBoolean("metadataWritten", false)) {
                    writeMetadata();
                }
                updateNotification();
                Log.i(TAG, "remote bridge started on " + listenPort);
            } catch (Throwable t) {
                bridgeStartRequested = false;
                running = false;
                lastError = "bridge start failed: " + t;
                Log.w(TAG, "bridge start failed", t);
            }
        }, "shizuku-bridge-start").start();
    }

    private void stopRemoteBridge() {
        IShellService service = shellService;
        if (service != null) {
            try {
                service.stopBridge();
            } catch (Throwable t) {
                lastError = "stop failed: " + t;
            }
        }
        running = false;
        listenPort = 0;
        bridgeStartRequested = false;
        shellService = null;
        try {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true);
        } catch (Throwable ignored) {
        }
    }

    private void applyKeepAliveSettings() {
        IShellService service = shellService;
        if (service == null || keepAliveApplied) {
            return;
        }
        keepAliveApplied = true;
        new Thread(() -> {
            try {
                String pkg = getPackageName();
                String command = "dumpsys deviceidle whitelist +" + pkg
                        + "; cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow"
                        + "; cmd appops set " + pkg + " RUN_IN_BACKGROUND allow"
                        + "; am set-standby-bucket " + pkg + " active";
                String result = service.execJson(command, 15_000);
                Log.i(TAG, "keepalive applied: " + result);
            } catch (Throwable t) {
                keepAliveApplied = false;
                Log.w(TAG, "keepalive failed", t);
            }
        }, "shizuku-bridge-keepalive").start();
    }

    private void startForegroundCompat() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Shizuku 桥接服务", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setContentTitle("Shizuku 桥接服务")
                .setContentText(running
                        ? "监听 127.0.0.1:" + listenPort
                        : "正在启动…")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true);
        Intent intent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        builder.setContentIntent(pendingIntent);
        return builder.build();
    }

    private void updateNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    private void writeMetadata() {
        try {
            JSONObject metadata = new JSONObject();
            metadata.put("port", listenPort);
            metadata.put("token", token);
            metadata.put("package", getPackageName());
            metadata.put("pid", android.os.Process.myPid());
            metadata.put("transport", "tcp-loopback");
            metadata.put("updatedAt", System.currentTimeMillis());
            writeSharedFile(META_NAME, "application/json", metadata.toString(2));
        } catch (Throwable t) {
            lastError = "writeMetadata failed: " + t;
            Log.w(TAG, "writeMetadata failed", t);
        }
    }

    private void writeSharedFile(String name, String mime, String content) throws Exception {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = getContentResolver();
            Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            String relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + META_DIR + "/";
            Uri uri = null;
            try (Cursor cursor = resolver.query(
                    collection,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                            + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                    new String[]{name, relativePath},
                    null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    uri = ContentUris.withAppendedId(collection, cursor.getLong(0));
                }
            }
            if (uri == null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath);
                uri = resolver.insert(collection, values);
            }
            if (uri == null) {
                throw new IOException("MediaStore insert failed");
            }
            try (OutputStream output = resolver.openOutputStream(uri, "wt")) {
                if (output == null) {
                    throw new IOException("openOutputStream failed");
                }
                output.write(bytes);
            }
        } else {
            File directory = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    META_DIR);
            if (!directory.exists() && !directory.mkdirs()) {
                throw new IOException("mkdirs failed: " + directory);
            }
            File file = new File(directory, name);
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(bytes);
            }
        }
    }
}
