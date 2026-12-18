package com.example.shizukuconsole;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.Manifest;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int REQUEST_SHIZUKU_PERMISSION = 1001;
    private static final int REQUEST_NOTIFICATIONS = 1002;
    private static final int REQUEST_STORAGE = 1003;
    private static final int MAX_LOG_CHARS = 120_000;

    private TextView statusText;
    private EditText commandInput;
    private CheckBox rootCheck;
    private Button btnPermission;
    private Button btnBind;
    private Button btnRun;
    private Button btnClear;
    private Button btnBridge;
    private TextView bridgeText;
    private TextView outputText;
    private ScrollView outputScroll;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private IShellService shellService;
    private boolean bindingRequested;
    private boolean destroyed;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener = () -> {
        updateStatus();
        if (hasPermission()) {
            bindShellService();
        }
    };

    private final Shizuku.OnBinderDeadListener binderDeadListener = () -> {
        shellService = null;
        bindingRequested = false;
        appendLog("\n[Shizuku 已断开]\n");
        updateStatus();
    };

    private final Shizuku.OnRequestPermissionResultListener permissionResultListener =
            (requestCode, grantResult) -> {
                if (requestCode != REQUEST_SHIZUKU_PERMISSION) {
                    return;
                }
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    appendLog("\n[Shizuku 授权成功]\n");
                    bindShellService();
                } else {
                    appendLog("\n[Shizuku 授权被拒绝]\n");
                }
                updateStatus();
            };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            bindingRequested = false;
            if (binder != null && binder.pingBinder()) {
                shellService = IShellService.Stub.asInterface(binder);
                appendLog("\n[已连接 Shizuku shell 服务]\n");
            } else {
                shellService = null;
                appendLog("\n[Shizuku 返回了无效服务]\n");
            }
            updateStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shellService = null;
            bindingRequested = false;
            appendLog("\n[Shizuku shell 服务已断开]\n");
            updateStatus();
        }
    };

    private final Shizuku.UserServiceArgs userServiceArgs =
            new Shizuku.UserServiceArgs(
                    new ComponentName(BuildConfig.APPLICATION_ID, ShizukuShellService.class.getName()))
                    .daemon(true)
                    .processNameSuffix("shell")
                    .debuggable(BuildConfig.DEBUG)
                    .version(BuildConfig.VERSION_CODE);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        commandInput = findViewById(R.id.commandInput);
        rootCheck = findViewById(R.id.rootCheck);
        btnPermission = findViewById(R.id.btnPermission);
        btnBind = findViewById(R.id.btnBind);
        btnRun = findViewById(R.id.btnRun);
        btnClear = findViewById(R.id.btnClear);
        btnBridge = findViewById(R.id.btnBridge);
        bridgeText = findViewById(R.id.bridgeText);
        outputText = findViewById(R.id.outputText);
        outputScroll = findViewById(R.id.outputScroll);

        btnPermission.setOnClickListener(v -> requestShizukuPermission());
        btnBind.setOnClickListener(v -> bindShellService());
        btnRun.setOnClickListener(v -> runCommand());
        btnClear.setOnClickListener(v -> outputText.setText(""));
        btnBridge.setOnClickListener(v -> toggleBridge());

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        Shizuku.addRequestPermissionResultListener(permissionResultListener);

        updateStatus();
        updateBridgeUi();
        if (hasPermission()) {
            bindShellService();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
        updateBridgeUi();
        if (hasPermission() && shellService == null && !bindingRequested) {
            bindShellService();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        Shizuku.removeRequestPermissionResultListener(permissionResultListener);
        try {
            if (shellService != null || bindingRequested) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, false);
            }
        } catch (Throwable ignored) {
        }
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }

    private boolean hasPermission() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void requestShizukuPermission() {
        if (!Shizuku.pingBinder()) {
            toast("Shizuku 未运行，请先启动 Shizuku");
            updateStatus();
            return;
        }
        try {
            if (hasPermission()) {
                toast("已经拥有 Shizuku 授权");
                bindShellService();
                return;
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                toast("之前拒绝过授权，可在 Shizuku 应用里手动允许本应用");
            }
            Shizuku.requestPermission(REQUEST_SHIZUKU_PERMISSION);
        } catch (Throwable t) {
            appendLog("\n[申请授权失败] " + t + "\n");
        }
    }

    private void toggleBridge() {
        if (BridgeService.isRunning()) {
            startService(new Intent(this, BridgeService.class)
                    .setAction(BridgeService.ACTION_STOP));
            mainHandler.postDelayed(this::updateBridgeUi, 500);
            return;
        }
        if (!hasPermission()) {
            toast("先点「申请授权」并连接 Shizuku");
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT <= 28
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQUEST_STORAGE);
        }
        startForegroundService(new Intent(this, BridgeService.class));
        mainHandler.postDelayed(this::updateBridgeUi, 800);
    }

    private void updateBridgeUi() {
        if (bridgeText == null || btnBridge == null) {
            return;
        }
        if (BridgeService.isRunning()) {
            bridgeText.setText("桥接：127.0.0.1:" + BridgeService.getListenPort()
                    + "\n配置：Download/" + BridgeService.META_DIR + "/" + BridgeService.META_NAME);
            btnBridge.setText("停止桥接");
        } else {
            String error = BridgeService.getLastError();
            bridgeText.setText("桥接：未运行"
                    + (error == null || error.isEmpty() ? "" : "\n" + error));
            btnBridge.setText("启动桥接");
        }
    }

    private void bindShellService() {
        if (shellService != null || bindingRequested) {
            return;
        }
        if (!Shizuku.pingBinder()) {
            toast("Shizuku 未运行");
            return;
        }
        if (!hasPermission()) {
            toast("先点「申请授权」");
            return;
        }
        if (Shizuku.getVersion() < 10) {
            toast("需要 Shizuku API v10 或更高版本");
            return;
        }
        try {
            bindingRequested = true;
            Shizuku.bindUserService(userServiceArgs, serviceConnection);
            updateStatus();
        } catch (Throwable t) {
            bindingRequested = false;
            appendLog("\n[绑定 UserService 失败] " + t + "\n");
            updateStatus();
        }
    }

    private void runCommand() {
        String raw = commandInput.getText().toString().trim();
        if (raw.isEmpty()) {
            toast("先输入命令");
            return;
        }
        final IShellService service = shellService;
        if (service == null) {
            toast("服务还没连接，先授权并点「连接」");
            return;
        }

        String command = raw;
        int timeout = 30_000;
        if (rootCheck.isChecked()) {
            int serviceUid;
            try {
                serviceUid = service.getUid();
            } catch (RemoteException e) {
                serviceUid = -1;
            }
            if (serviceUid != 0) {
                command = "su -c " + shellQuote(raw);
                timeout = 60_000;
            }
        }

        final String finalCommand = command;
        final int finalTimeout = timeout;
        btnRun.setEnabled(false);
        appendLog("\n$ " + raw + "\n");

        executor.execute(() -> {
            String result;
            try {
                result = service.exec(finalCommand, finalTimeout);
            } catch (Throwable t) {
                result = "调用 Shizuku 服务失败：" + t + "\n";
            }
            final String out = result;
            mainHandler.post(() -> {
                if (destroyed) {
                    return;
                }
                appendLog(out);
                btnRun.setEnabled(true);
            });
        });
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private void updateStatus() {
        String status = computeStatus();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            statusText.setText(status);
        } else {
            mainHandler.post(() -> {
                if (!destroyed) {
                    statusText.setText(status);
                }
            });
        }
    }

    private String computeStatus() {
        try {
            if (!Shizuku.pingBinder()) {
                return "Shizuku：未运行";
            }
            if (Shizuku.isPreV11()) {
                return "Shizuku：版本过旧（需要 v11+）";
            }
            String permission =
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                            ? "已授权"
                            : "未授权";
            int uid = Shizuku.getUid();
            String backend = uid == 0 ? "root" : "shell(uid=" + uid + ")";
            String service = "服务未连接";
            if (shellService != null) {
                try {
                    service = "服务已连接(uid=" + shellService.getUid() + ")";
                } catch (Throwable t) {
                    service = "服务异常";
                }
            } else if (bindingRequested) {
                service = "正在连接服务…";
            }
            return "Shizuku v" + Shizuku.getVersion()
                    + " · " + backend + " · " + permission + " · " + service;
        } catch (Throwable t) {
            return "Shizuku 状态异常：" + t.getClass().getSimpleName();
        }
    }

    private void appendLog(String text) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            appendLogUi(text);
        } else {
            mainHandler.post(() -> {
                if (!destroyed) {
                    appendLogUi(text);
                }
            });
        }
    }

    private void appendLogUi(String text) {
        outputText.append(text);
        CharSequence content = outputText.getText();
        if (content.length() > MAX_LOG_CHARS) {
            outputText.setText(content.subSequence(content.length() - MAX_LOG_CHARS / 2, content.length()));
        }
        outputScroll.post(() -> outputScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
