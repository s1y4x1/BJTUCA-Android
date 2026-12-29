package cn.bjtu.courseassistant;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.provider.Settings;
import android.webkit.*;
import android.widget.*;
import android.view.View;
import android.view.ViewGroup;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.WebSettingsCompat;

/** Local UI and background WebViews, isolated remote tabs, one shared cookie jar. */
public final class MainActivity extends Activity {
    static final String ORIGIN = "https://bjtu-app.local/";
    final Handler main = new Handler(Looper.getMainLooper());
    final ExecutorService workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(128), new ThreadPoolExecutor.AbortPolicy());
    final ExecutorService ioWorkers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(128), new ThreadPoolExecutor.AbortPolicy());
    final Map<Integer, Tab> tabs = new LinkedHashMap<>();
    final Set<WebView> popupViews = new HashSet<>();
    final List<String> errors = new ArrayList<>();
    JSONObject storage, session = new JSONObject(), sync = new JSONObject(), manifest;
    LinearLayout root, container;
    TextView title;
    Tab background, active;
    int nextTab = 1;
    boolean backgroundReady;
    volatile boolean destroyed;
    volatile String bootState = "{}";
    boolean recoveryScheduled;
    ContentObserver systemObserver;
    static boolean crashRecorderInstalled;
    ValueCallback<Uri[]> fileCallback;
    HostRouter.Pending savePending;
    String saveRequestId;
    NativeNetwork network;
    HostRouter router;
    ExtensionPackages packages;
    File extensionDirectory;
    final ExecutorService packageWorkers = Executors.newSingleThreadExecutor();
    boolean packageBusy, resumed, appReady, versionConfirmed, handlingBack, adapterRefreshAttempted;
    long lastUpdateCheck;
    String dismissedUpdate = "";
    JSONObject availableRelease;
    String availableApk = "", dismissedApk = "";
    File downloadedApk;
    AlertDialog packageDialog;
    final Runnable updateTick = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            if (resumed) checkExtensionUpdate(false);
            main.postDelayed(this, 5 * 60 * 1000);
        }
    };
    View fullscreenVideo;
    WebChromeClient.CustomViewCallback fullscreenCallback;
    static final class Tab {
        int id; WebView view; boolean trusted, disposed; String url = "", title = "页面";
        final String token = UUID.randomUUID().toString();
    }
    static JSONObject obj(Object... pairs) {
        JSONObject o = new JSONObject();
        try { for (int i = 0; i < pairs.length; i += 2) o.put(String.valueOf(pairs[i]), pairs[i + 1] == null ? JSONObject.NULL : pairs[i + 1]); }
        catch (JSONException e) { throw new IllegalArgumentException(e); } return o;
    }
    static JSONArray array(Object... values) { return new JSONArray(Arrays.asList(values)); }
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (Build.VERSION.SDK_INT >= 33) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::onBackPressed);
        installCrashRecorder();
        try {
            packages = new ExtensionPackages(this);
            extensionDirectory = packages.startVersion();
            if (extensionDirectory == null) showExtensionSetup();
            else { startApp(); main.postDelayed(updateTick, 5000); }
        }
        catch (Exception error) { log("启动失败：" + error); showFailure("启动失败，请查看运行日志或更新系统 WebView。\n" + error.getMessage()); }
    }
    void showExtensionSetup() {
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(24, 48, 24, 24);
        TextView text = new TextView(this);
        TextView heading = new TextView(this); heading.setText("BJTU 课程助手"); heading.setTextSize(26); heading.setTypeface(null, android.graphics.Typeface.BOLD);
        heading.setTextColor(android.graphics.Color.BLACK); box.addView(heading);
        text.setText("\n此 APK 仅包含 Android 运行层，首次使用需要下载扩展代码。账号和设置保存在应用本机；扩展更新无需重新安装 APK。\n\n下载及安装失败不会清空账号、设置或下载的文件。"); box.addView(text);
        Button install = new Button(this); install.setText("下载并安装扩展"); install.setOnClickListener(v -> checkExtensionUpdate(true)); box.addView(install);
        setContentView(box);
    }
    void checkExtensionUpdate(boolean manual) {
        if (destroyed || packageBusy || !manual && (!resumed || !versionConfirmed || manifest == null || System.currentTimeMillis() - lastUpdateCheck < 5 * 60 * 1000)) return;
        if (manifest != null && !versionConfirmed) { if (manual) Toast.makeText(this, "请等待工作台完成启动验证；启动失败可重新打开应用以回退", Toast.LENGTH_LONG).show(); return; }
        packageBusy = true; lastUpdateCheck = System.currentTimeMillis();
        if (manual) Toast.makeText(this, "正在检查扩展更新…", Toast.LENGTH_SHORT).show();
        packageWorkers.execute(() -> {
            try {
                JSONObject release = packages.check();
                boolean failedPreviously = release.optString("ver").equals(packages.state().optString("failedVersion"));
                boolean adapterOutdated = packages.adapterOutdated();
                String candidate = "";
                try { candidate = new AppUpdates(this, packages).latest(); }
                catch (Exception error) { log("Android 应用更新检查失败：" + error); }
                final String apk = candidate;
                boolean apkUpdate = new AppUpdates(this, packages).isCandidate(apk);
                main.post(() -> {
                    packageBusy = false; if (destroyed) return;
                    availableApk = apkUpdate && (manual || !apk.equals(dismissedApk)) ? apk : "";
                    if (adapterOutdated && manifest != null && release.optString("ver").equals(manifest.optString("version"))) {
                        // The APK ships newer Android adapter patches than the already-installed extension copy.
                        // Refresh the same extension version once so those patches are applied without touching user data.
                        if (!adapterRefreshAttempted && !(failedPreviously && !manual)) {
                            adapterRefreshAttempted = true;
                            if (resumed) { availableRelease = null; installExtension(release); return; }
                        }
                    }
                    if (!(failedPreviously && !manual) && (manifest == null || ExtensionPackages.compareVersions(release.optString("ver"), manifest.optString("version")) > 0)) {
                        availableRelease = release;
                        if (resumed && (manual || !dismissedUpdate.equals(release.optString("ver")))) showExtensionUpdate(release);
                    } else if (!availableApk.isEmpty() && resumed) showApkUpdate();
                    else if (manual && manifest != null) {
                        String installedVersion = manifest.optString("version");
                        if (ExtensionPackages.compareVersions(release.optString("ver"), installedVersion) == 0) {
                            new AlertDialog.Builder(this).setTitle("当前扩展已是最新版本：" + installedVersion)
                                .setMessage("可重新下载并用当前 Android 应用适配扩展资源，以启用新增模块。已保存设置、账号和聊天记录不会被清除。")
                                .setPositiveButton("重新下载并安装", (d, w) -> installExtension(release))
                                .setNegativeButton("取消", null).show();
                        } else Toast.makeText(this, "已安装的扩展版本高于更新源：" + installedVersion, Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception error) {
                log("扩展更新检查失败：" + error);
                main.post(() -> { packageBusy = false; if (!destroyed && manual) new AlertDialog.Builder(this).setTitle("检查扩展更新失败")
                    .setMessage(error.getMessage()).setPositiveButton("重试", (d, w) -> checkExtensionUpdate(true)).setNegativeButton("取消", null).show(); });
            }
        });
    }
    void showExtensionUpdate(JSONObject release) {
        if (packageDialog != null && packageDialog.isShowing()) return;
        String version = release.optString("ver"), name = release.optString("name");
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(manifest == null ? "安装扩展 " + version : "发现扩展更新 " + version)
            .setMessage((name.isEmpty() ? "" : name + "\n\n") + release.optString("desc") + "\n\n安装完成后将重新加载应用页面；新版本无法启动时，下次打开自动回退。");
        Runnable later = () -> { dismissedUpdate = version; availableRelease = null; };
        String apk = availableApk;
        if (apk.isEmpty()) {
            builder.setPositiveButton("下载并安装", (d, w) -> installExtension(release))
                .setNegativeButton("稍后再说", (d, w) -> later.run());
        } else {
            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setBaselineAligned(false);
            addUpdateAction(actions, "更新Android应用", 2, () -> downloadApk(apk));
            addUpdateAction(actions, manifest == null ? "安装扩展" : "更新扩展", 1, () -> installExtension(release));
            addUpdateAction(actions, "稍后再说", 1, later);
            builder.setView(actions);
        }
        packageDialog = builder.create();
        packageDialog.setOnCancelListener(d -> later.run());
        packageDialog.show();
    }
    private void addUpdateAction(LinearLayout row, String label, int weight, Runnable action) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setMaxLines(1);
        button.setPadding(0, 0, 0, 0);
        button.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        button.setOnClickListener(v -> {
            packageDialog.dismiss();
            action.run();
        });
        row.addView(button, new LinearLayout.LayoutParams(0, Math.round(48 * getResources().getDisplayMetrics().density), weight));
    }
    void showApkUpdate() {
        if (availableApk.isEmpty() || packageDialog != null && packageDialog.isShowing()) return;
        String address = availableApk;
        String currentVersion;
        try { currentVersion = new AppUpdates(this, packages).currentVersion(); }
        catch (Exception error) { currentVersion = "未知"; }
        String latestVersion = AppUpdates.advertisedVersion(address);
        packageDialog = new AlertDialog.Builder(this).setTitle("发现 Android 应用更新")
            .setMessage("当前版本：" + currentVersion + "\n最新版本：" + (latestVersion.isEmpty() ? "下载后确认" : latestVersion)
                + "\n\n将下载更新安装包，验证包名、版本和签名后交由系统安装。无需卸载，原账号和设置会保留。")
            .setPositiveButton("下载并安装", (d, w) -> downloadApk(address))
            .setNegativeButton("稍后再说", (d, w) -> { dismissedApk = address; availableApk = ""; }).create();
        packageDialog.setOnCancelListener(d -> { dismissedApk = address; availableApk = ""; }); packageDialog.show();
    }
    void downloadApk(String address) {
        if (destroyed || packageBusy) return;
        packageBusy = true; availableRelease = null; availableApk = "";
        LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL); layout.setPadding(32, 16, 32, 16);
        TextView status = new TextView(this); status.setText("正在准备下载…"); layout.addView(status);
        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setIndeterminate(true); progress.setMax(1000); layout.addView(progress);
        packageDialog = new AlertDialog.Builder(this).setTitle("更新 Android 应用").setView(layout).create(); packageDialog.setCancelable(false); packageDialog.show();
        packageWorkers.execute(() -> {
            final long[] last = {0};
            try {
                File apk = new AppUpdates(this, packages).download(address, (stage, done, total) -> {
                    long now = android.os.SystemClock.elapsedRealtime(); if (done != total && now - last[0] < 100) return; last[0] = now;
                    main.post(() -> { if (!destroyed) { status.setText(stage + (total > 0 ? String.format(Locale.ROOT, "\n%.2f / %.2f MiB", done / 1048576.0, total / 1048576.0) : "")); progress.setIndeterminate(total <= 0); if (total > 0) progress.setProgress((int)Math.min(1000, done * 1000 / total)); } });
                });
                main.post(() -> { if (!destroyed) { packageBusy = false; packageDialog.dismiss(); downloadedApk = apk; dismissedApk = address; openApkInstaller(); } });
            } catch (Exception error) {
                log("应用更新失败：" + error);
                main.post(() -> { packageBusy = false; if (!destroyed) { packageDialog.dismiss(); new AlertDialog.Builder(this).setTitle("应用更新失败").setMessage(error.getMessage()).setPositiveButton("关闭", null).show(); } });
            }
        });
    }
    void openApkInstaller() {
        if (downloadedApk == null || !downloadedApk.isFile()) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this).setTitle("允许安装应用更新")
                .setMessage("请在系统设置中允许 BJTU 课程助手安装应用，然后返回继续安装。")
                .setPositiveButton("前往允许", (d, w) -> startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())), 1003))
                .setNegativeButton("取消", null).show(); return;
        }
        try {
            Uri uri = androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".apk-updates", downloadedApk);
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (Exception error) { log("打开安装程序失败：" + error); Toast.makeText(this, "无法打开系统安装程序：" + error.getMessage(), Toast.LENGTH_LONG).show(); }
    }
    void installExtension(JSONObject release) {
        if (packageBusy || destroyed) return;
        packageBusy = true; availableRelease = null;
        LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL); layout.setPadding(32, 16, 32, 16);
        TextView status = new TextView(this); status.setText("正在准备下载…"); layout.addView(status);
        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setIndeterminate(true); progress.setMax(1000); layout.addView(progress);
        packageDialog = new AlertDialog.Builder(this).setTitle("正在安装扩展 " + release.optString("ver")).setView(layout).create();
        packageDialog.setCancelable(false); packageDialog.show();
        packageWorkers.execute(() -> {
            final long[] lastReport = {0}; final String[] lastStage = {""};
            try {
                packages.install(release, (stage, completed, total) -> {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (stage.equals(lastStage[0]) && completed != total && now - lastReport[0] < 100) return;
                    lastReport[0] = now; lastStage[0] = stage;
                    main.post(() -> {
                        if (destroyed) return;
                        status.setText(stage + (total > 1 ? String.format(Locale.ROOT, "\n%.2f / %.2f MiB", completed / 1048576.0, total / 1048576.0) : ""));
                        progress.setIndeterminate(total < 1); if (total > 0) progress.setProgress((int) Math.min(1000, completed * 1000 / total));
                    });
                });
                main.post(() -> { if (!destroyed) { packageBusy = false; packageDialog.dismiss(); recreate(); } });
            } catch (Exception error) {
                log("扩展安装失败：" + error);
                main.post(() -> {
                    packageBusy = false; if (destroyed) return; packageDialog.dismiss();
                    new AlertDialog.Builder(this).setTitle("扩展安装失败，原版本及数据已保留").setMessage(error.getMessage())
                        .setPositiveButton("重试", (d, w) -> installExtension(release)).setNegativeButton("取消", null).show();
                });
            }
        });
    }
    void extensionStarted() {
        if (!backgroundReady || !appReady || versionConfirmed) return;
        try { packages.confirmStarted(extensionDirectory); }
        catch (Exception error) { log("无法保存扩展启动验证记录：" + error); }
        versionConfirmed = true;
        main.post(() -> checkExtensionUpdate(false));
        packageWorkers.execute(() -> { try { packages.prune(); } catch (Exception error) { log("旧扩展目录清理失败：" + error); } });
    }
    void startApp() {
        try {
            try { storage = new JSONObject(getPreferences(0).getString("storage", "{}")); }
            catch (JSONException invalid) {
                getPreferences(0).edit().putString("storageRecoveryBackup", getPreferences(0).getString("storage", "{}")).apply();
                storage = new JSONObject(); log("已忽略损坏的启动设置，原记录已另存备份");
            }
            manifest = ExtensionPackages.manifest(extensionDirectory);
            storage.put("platformEnabled", obj("ve", true)); storage.put("casLoginPlatform", "SSO");
            storage.put("groupExtensionTabsEnabled", false);
            // Seed before the extension's initial reconcile (its desktop default is true).
            if (!storage.has("chatroomBackgroundEnabled")) storage.put("chatroomBackgroundEnabled", false);
        } catch (Exception e) { throw new IllegalStateException(e); }
        CookieManager.getInstance().setAcceptCookie(true);
        network = new NativeNetwork(this); router = new HostRouter(this);
        root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        Button home = new Button(this); home.setText("课程"); home.setOnClickListener(v -> home()); bar.addView(home);
        title = new TextView(this); title.setSingleLine(true); title.setText("正在启动…");
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button pages = new Button(this); pages.setText("页面"); pages.setOnClickListener(v -> showTabs()); bar.addView(pages);
        Button refresh = new Button(this); refresh.setText("刷新"); refresh.setOnClickListener(v -> { if (active != null) active.view.reload(); }); bar.addView(refresh);
        Button update = new Button(this); update.setText("更新"); update.setOnClickListener(v -> checkExtensionUpdate(true)); bar.addView(update);
        root.addView(bar); container = new LinearLayout(this); root.addView(container, new LinearLayout.LayoutParams(-1, 0, 1));
        root.setOnApplyWindowInsetsListener((v, insets) -> { v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom()); return insets; });
        setContentView(root);
        String lastCrash = getPreferences(0).getString("lastCrash", "");
        if (!lastCrash.isEmpty()) log("上次异常退出：" + lastCrash);
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                List<ApplicationExitInfo> exits = ((ActivityManager) getSystemService(ACTIVITY_SERVICE)).getHistoricalProcessExitReasons(getPackageName(), 0, 3);
                for (ApplicationExitInfo exit : exits) log("系统进程退出记录：time=" + exit.getTimestamp() + ", reason=" + exit.getReason()
                    + ", pssKiB=" + exit.getPss() + ", rssKiB=" + exit.getRss() + ", " + exit.getDescription());
            } catch (Exception error) { log("无法读取系统退出记录：" + error.getClass().getSimpleName()); }
        }
        refreshBootState(); applyNativeAppearance();
        systemObserver = new ContentObserver(main) { @Override public void onChange(boolean selfChange) { updateSystemSettings(); } };
        getContentResolver().registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, systemObserver);
        background = create(0, ORIGIN + "android/background.html", false);
        root.addView(background.view, new LinearLayout.LayoutParams(1, 1));
        main.postDelayed(() -> { if (!backgroundReady && !isFinishing()) title.setText("后台启动中，可在页面菜单查看日志"); }, 20000);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 3);
        if (Build.VERSION.SDK_INT <= 28 && checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.WRITE_EXTERNAL_STORAGE"}, 4);
    }
    void installCrashRecorder() {
        if (crashRecorderInstalled) return;
        crashRecorderInstalled = true;
        SharedPreferences preferences = getPreferences(0);
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringWriter text = new StringWriter(); error.printStackTrace(new PrintWriter(text));
                String stack = text.toString();
                preferences.edit().putString("lastCrash", stack.substring(0, Math.min(stack.length(), 12000))).commit();
            } catch (Exception ignored) { /* Do not replace Android's fatal-error handler. */ }
            if (previous != null) previous.uncaughtException(thread, error);
            else { android.os.Process.killProcess(android.os.Process.myPid()); System.exit(10); }
        });
    }
    void showFailure(String message) {
        LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(24, 48, 24, 24);
        TextView text = new TextView(this); text.setText(message); box.addView(text);
        Button retry = new Button(this); retry.setText("重新加载"); retry.setOnClickListener(v -> recreate()); box.addView(retry);
        Button logs = new Button(this); logs.setText("运行日志"); logs.setOnClickListener(v -> showLogs()); box.addView(logs);
        setContentView(box);
    }
    JSONObject systemSettings() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        float scale = Settings.Global.getFloat(getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1);
        return obj("dark", dark, "animationScale", Float.isFinite(scale) && scale >= 0 ? scale : 1);
    }
    void refreshBootState() {
        // Serialize mutable JSON only on the UI thread. Asset interception reads this immutable snapshot.
        bootState = obj("storage", storage, "session", session, "sync", sync, "manifest", manifest, "system", systemSettings()).toString().replace("<", "\\u003c");
    }
    void updateSystemSettings() {
        if (destroyed || storage == null || manifest == null) return;
        refreshBootState(); applyNativeAppearance(); broadcast("system.changed", array(systemSettings()));
    }
    void applyNativeAppearance() {
        if (root == null) return;
        String mode = storage.optString("themeMode", "system");
        boolean dark = mode.equals("dark") || mode.equals("system") && systemSettings().optBoolean("dark");
        int backgroundColor = dark ? 0xff0f172a : 0xfff9f9f9, foregroundColor = dark ? 0xffe2e8f0 : 0xff111827;
        root.setBackgroundColor(backgroundColor); tintText(root, foregroundColor);
        getWindow().setStatusBarColor(backgroundColor); getWindow().setNavigationBarColor(backgroundColor);
        int flags = root.getSystemUiVisibility();
        flags = dark ? flags & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            : flags | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        root.setSystemUiVisibility(flags);
    }
    void tintText(View view, int color) {
        if (view instanceof WebView) return;
        if (view instanceof TextView) ((TextView) view).setTextColor(color);
        if (view instanceof Button) view.setBackgroundTintList(android.content.res.ColorStateList.valueOf(color == 0xffe2e8f0 ? 0xff334155 : 0xffe5e7eb));
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) tintText(((ViewGroup) view).getChildAt(i), color);
    }
    private boolean chatServiceRequested;
    void syncChatService() {
        Intent service = new Intent(this, ChatSessionService.class);
        if (destroyed || !backgroundReady || !storage.optBoolean("chatroomBackgroundEnabled")) {
            if (chatServiceRequested) stopService(service);
            chatServiceRequested = false;
            return;
        }
        if (!resumed || chatServiceRequested) return;
        service.putExtra("callback", new ResultReceiver(main) {
            @Override protected void onReceiveResult(int code, Bundle data) {
                if (destroyed) return;
                chatServiceRequested = false;
                if (code == ChatSessionService.STOP) {
                    // Persist immediately even if the hidden renderer is throttled.
                    router.dispatch(background, "chat-service-stop", "storage.set",
                        obj("area", "local", "values", obj("chatroomBackgroundEnabled", false)));
                } else chatServiceFailed(data.getString("error"));
            }
        });
        try {
            startForegroundService(service);
            chatServiceRequested = true;
        } catch (RuntimeException e) { chatServiceFailed(e.toString()); }
    }
    private void chatServiceFailed(String error) {
        log("聊天室前台服务启动失败：" + error);
        Toast.makeText(this, "聊天室后台服务启动失败，回到前台后重试", Toast.LENGTH_LONG).show();
    }
    @Override protected void onResume() {
        super.onResume(); resumed = true; updateSystemSettings();
        syncChatService();
        if (availableRelease != null && !packageBusy && !dismissedUpdate.equals(availableRelease.optString("ver"))) showExtensionUpdate(availableRelease);
        else if (!availableApk.isEmpty() && !packageBusy) showApkUpdate();
        else if (packages != null) checkExtensionUpdate(false);
    }
    @Override protected void onPause() { resumed = false; super.onPause(); }
    @Override public void onConfigurationChanged(Configuration configuration) { super.onConfigurationChanged(configuration); updateSystemSettings(); }
    static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] buf = new byte[32768]; int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n); return out.toByteArray();
    }
    Tab create(int id, String url, boolean foreground) {
        Tab tab = new Tab(); tab.id = id; tab.trusted = url.startsWith(ORIGIN); tab.url = url;
        tab.view = new WebView(this); WebSettings s = tab.view.getSettings();
        tab.view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, false);
        s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setAllowFileAccess(false); s.setAllowContentAccess(true);
        s.setSupportMultipleWindows(true); s.setJavaScriptCanOpenWindowsAutomatically(true);
        // The trusted local application connects to user-selected LAN ws:// servers.
        // External websites retain the stricter mixed-content policy.
        s.setMixedContentMode(tab.trusted ? WebSettings.MIXED_CONTENT_ALWAYS_ALLOW : WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE); s.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(tab.view, true);
        if (tab.trusted) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) throw new IllegalStateException("请先更新 Android System WebView 或 Chrome 后启动应用");
            WebViewCompat.addWebMessageListener(tab.view, "BjtuHost", Collections.singleton("https://bjtu-app.local"),
                (view, message, source, isMainFrame, replyProxy) -> {
                    if (!"https".equals(source.getScheme()) || !"bjtu-app.local".equals(source.getHost())) return;
                    try { JSONObject req = new JSONObject(message.getData()); router.dispatch(tab, req.getString("id"), req.getString("op"), req.optJSONObject("args") == null ? new JSONObject() : req.getJSONObject("args")); }
                    catch (Exception e) { log(e.toString()); }
                });
        }
        tab.view.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                if (!"bjtu-app.local".equals(request.getUrl().getHost())) return null;
                String path = request.getUrl().getPath();
                if (path == null || path.contains("..") || path.contains("\\")) return errorResponse(403, "Forbidden");
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(path));
                if (path.endsWith(".js") || path.endsWith(".mjs")) mime = "application/javascript";
                if (path.endsWith(".wasm")) mime = "application/wasm";
                try {
                    InputStream input;
                    if (Arrays.asList("/android/runtime.js", "/android/background-start.js", "/android/mobile.js", "/android/mobile.css").contains(path)) {
                        // APK upgrades must immediately use their matching native-host runtime.
                        input = getAssets().open(path.substring(1));
                    } else {
                        File file = new File(extensionDirectory, path.substring(1));
                        if (!file.getCanonicalPath().startsWith(extensionDirectory.getCanonicalPath() + File.separator)) return errorResponse(403, "Forbidden");
                        input = new FileInputStream(file);
                    }
                    if (path.endsWith(".html")) {
                        String html = new String(read(input), StandardCharsets.UTF_8); input.close();
                        String boot = bootState;
                        html = html.replaceFirst("(?i)<head[^>]*>", "$0" + java.util.regex.Matcher.quoteReplacement("<script>globalThis.__androidBoot=Object.assign(" + boot + ",{id:" + tab.id + "});</script>"));
                        input = new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8));
                    }
                    return new WebResourceResponse(mime == null ? "application/octet-stream" : mime, "UTF-8", 200, "OK", Collections.singletonMap("Cache-Control", "no-store"), input);
                }
                catch (IOException e) { return errorResponse(404, "Not Found"); }
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                String next = request.getUrl().toString();
                if (tab.trusted != next.startsWith(ORIGIN)) { open(next, true); return true; }
                if (next.startsWith("https://") || next.startsWith("http://") || next.startsWith("about:") || next.startsWith("blob:")) return false;
                if (request.hasGesture()) try { startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl())); } catch (Exception ignored) {}
                return true;
            }
            @Override public void onPageStarted(WebView v, String uri, android.graphics.Bitmap icon) { tab.url = uri; broadcast("tabs.onUpdated", array(tab.id, obj("status", "loading", "url", uri), info(tab))); }
            @Override public void onPageFinished(WebView v, String uri) { tab.url = uri; broadcast("tabs.onUpdated", array(tab.id, obj("status", "complete"), info(tab))); CookieManager.getInstance().flush(); }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                tab.disposed = true;
                if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
                view.destroy(); network.closeOwner(tab.id);
                String message = "WebView 渲染进程退出：crashed=" + detail.didCrash() + ", priority=" + detail.rendererPriorityAtExit();
                log(message); getPreferences(0).edit().putString("lastCrash", message).apply();
                if (!recoveryScheduled && !destroyed) {
                    recoveryScheduled = true;
                    long previous = getPreferences(0).getLong("lastRendererRecovery", 0), now = System.currentTimeMillis();
                    getPreferences(0).edit().putLong("lastRendererRecovery", now).apply();
                    main.postDelayed(() -> { if (!destroyed && !isFinishing()) {
                        if (now - previous > 60000) recreate();
                        else showFailure("网页渲染进程连续退出，已停止自动重启。请关闭多余页面或更新系统 WebView，然后重新加载。");
                    } }, 300);
                }
                return true;
            }
        });
        tab.view.setWebChromeClient(new WebChromeClient() {
            @Override public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreenVideo != null) { callback.onCustomViewHidden(); return; }
                fullscreenVideo = view; fullscreenCallback = callback; root.setVisibility(View.GONE);
                addContentView(view, new ViewGroup.LayoutParams(-1, -1));
                view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
            @Override public void onHideCustomView() { hideFullscreen(); }
            @Override public void onReceivedTitle(WebView v, String text) { tab.title = text; if (active == tab) title.setText(text); }
            @Override public boolean onConsoleMessage(ConsoleMessage message) {
                if (message.message().startsWith(tab.token)) router.scriptResult(message.message().substring(tab.token.length()));
                else if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) log(message.message()); return true;
            }
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null); fileCallback = callback;
                try { startActivityForResult(params.createIntent(), 1001); } catch (Exception e) { fileCallback.onReceiveValue(null); fileCallback = null; } return true;
            }
            @Override public boolean onCreateWindow(WebView view, boolean dialog, boolean gesture, Message message) {
                WebView popup = new WebView(MainActivity.this);
                popupViews.add(popup);
                popup.setWebViewClient(new WebViewClient() {
                    @Override public boolean shouldOverrideUrlLoading(WebView v, String next) { open(next, true); popupViews.remove(popup); popup.destroy(); return true; }
                    @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                        popupViews.remove(view); view.destroy(); log("临时窗口渲染进程退出：crashed=" + detail.didCrash()); return true;
                    }
                });
                ((WebView.WebViewTransport) message.obj).setWebView(popup); message.sendToTarget(); return true;
            }
        });
        tab.view.setDownloadListener((uri, ua, disposition, mime, length) -> { try { network.download(obj("url", uri, "filename", URLUtil.guessFileName(uri, disposition, mime))); } catch (Exception e) { log(e.toString()); } });
        tabs.put(id, tab); tab.view.loadUrl(url); if (foreground) select(tab);
        if (id != 0) broadcast("tabs.onCreated", array(info(tab))); return tab;
    }
    WebResourceResponse errorResponse(int status, String reason) { return new WebResourceResponse("text/plain", "UTF-8", status, reason, Collections.emptyMap(), new ByteArrayInputStream(new byte[0])); }
    JSONObject info(Tab t) { return obj("id", t.id, "windowId", t.id, "url", t.url, "title", t.title, "active", active == t, "status", !t.disposed && t.view.getProgress() == 100 ? "complete" : "loading", "pinned", false); }
    Tab open(String url, boolean foreground) { return create(nextTab++, url, foreground); }
    void select(Tab tab) { if (tab.id == 0 || tab.disposed) return; container.removeAllViews(); active = tab; container.addView(tab.view, new LinearLayout.LayoutParams(-1, -1)); tab.view.requestFocus(); title.setText(tab.title); }
    void home() { for (Tab t : tabs.values()) if (t.url.startsWith(ORIGIN + "app/app.html")) { select(t); return; } open(ORIGIN + "app/app.html", true); }
    void close(int id) { if (id == 0) return; Tab t = tabs.remove(id); if (t == null) return; network.closeOwner(id); if (active == t) { container.removeAllViews(); active = null; } if (!t.disposed) t.view.destroy(); t.disposed = true; broadcast("tabs.onRemoved", array(id, obj("windowId", id, "isWindowClosing", false))); broadcast("windows.onRemoved", array(id)); if (active == null) home(); }
    void log(String message) { android.util.Log.e("BJTUCA", message); main.post(() -> { errors.add(message); if (errors.size() > 100) errors.remove(0); }); }
    void hideFullscreen() {
        if (fullscreenVideo == null) return;
        ((ViewGroup) fullscreenVideo.getParent()).removeView(fullscreenVideo); fullscreenVideo = null;
        root.setVisibility(View.VISIBLE); root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        if (fullscreenCallback != null) fullscreenCallback.onCustomViewHidden(); fullscreenCallback = null;
    }
    void showTabs() {
        List<Tab> list = new ArrayList<>(); for (Tab t : tabs.values()) if (t.id != 0) list.add(t);
        String[] labels = new String[list.size()]; for (int i = 0; i < list.size(); i++) labels[i] = list.get(i).title;
        new AlertDialog.Builder(this).setTitle("应用内页面").setItems(labels, (d, i) -> select(list.get(i)))
            .setPositiveButton("关闭当前页", (d, w) -> { if (active != null) close(active.id); })
            .setNeutralButton("运行日志", (d, w) -> showLogs())
            .setNegativeButton("返回", null).show();
    }
    void showLogs() {
        String recent = String.join("\n\n", errors);
        String lastCrash = getPreferences(0).getString("lastCrash", "");
        if (!lastCrash.isEmpty() && !recent.contains(lastCrash)) recent += (recent.isEmpty() ? "" : "\n\n") + "上次异常退出：" + lastCrash;
        final String contents = recent;
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("运行日志（最近100条及上次异常）")
            .setMessage(contents.isEmpty() ? "暂无运行日志" : contents)
            .setNeutralButton("复制全部", null).setPositiveButton("关闭", null).create();
        dialog.show();
        TextView message = dialog.findViewById(android.R.id.message);
        if (message != null) message.setTextIsSelectable(true);
        Button copy = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        copy.setEnabled(!contents.isEmpty());
        copy.setOnClickListener(v -> {
            try {
                ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("BJTU 课程助手运行日志", contents));
                Toast.makeText(this, "已复制全部日志", Toast.LENGTH_SHORT).show();
            } catch (Exception error) {
                Toast.makeText(this, "复制失败：" + error.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
    }
    void sendSerialized(Tab tab, String packet) {
        if (tab == null || destroyed) return;
        Runnable deliver = () -> { if (!destroyed && !tab.disposed && tabs.get(tab.id) == tab) tab.view.evaluateJavascript("globalThis.__androidReceive?.(" + packet + ")", null); };
        if (Looper.myLooper() == main.getLooper()) deliver.run(); else main.post(deliver);
    }
    void send(Tab tab, JSONObject packet) { if (tab != null && !destroyed) sendSerialized(tab, packet.toString()); }
    void result(Tab tab, String id, Object value, String error) { send(tab, obj("type", "result", "id", id, "value", value, "error", error)); }
    void broadcast(String name, JSONArray args) {
        if (destroyed) return;
        // Serialize on the producer's thread, before it may mutate/reuse the JSON objects.
        final String packet = obj("type", "event", "name", name, "args", args).toString();
        Runnable deliver = () -> { if (!destroyed) for (Tab tab : tabs.values()) if (tab.trusted) sendSerialized(tab, packet); };
        if (Looper.myLooper() == main.getLooper()) deliver.run(); else main.post(deliver);
    }
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); String id = intent.getStringExtra("notificationId"); if (id != null) broadcast("notifications.onClicked", array(id)); }
    @Override protected void onActivityResult(int request, int resultCode, Intent data) {
        super.onActivityResult(request, resultCode, data);
        if (request == 1003) { if (getPackageManager().canRequestPackageInstalls()) openApkInstaller(); else Toast.makeText(this, "未允许安装应用，可稍后重试", Toast.LENGTH_LONG).show(); }
        if (request == 1001 && fileCallback != null) { fileCallback.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data)); fileCallback = null; }
        if (request == 1002 && savePending != null) {
            HostRouter.Pending pending = savePending; String bodyId = saveRequestId; savePending = null;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) { network.cleanup(bodyId); result(pending.tab, pending.id, null, "已取消保存"); return; }
            Uri destination = data.getData();
            ioWorkers.execute(() -> { try (InputStream in = new FileInputStream(network.bodies.get(bodyId).file); OutputStream out = getContentResolver().openOutputStream(destination)) {
                byte[] buffer = new byte[65536]; int count; while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                result(pending.tab, pending.id, destination.toString(), null);
            } catch (Exception e) { result(pending.tab, pending.id, null, e.getMessage()); } finally { network.cleanup(bodyId); } });
        }
    }
    @Override public void onBackPressed() {
        if (fullscreenVideo != null) { hideFullscreen(); return; }
        if (handlingBack) return;
        Tab tab = active;
        if (tab != null && !tab.disposed && tab.trusted && tab.url.startsWith(ORIGIN + "app/app.html")) {
            handlingBack = true;
            tab.view.evaluateJavascript("globalThis.AndroidRuntime?.handleBack?.() === true", result -> {
                handlingBack = false;
                if (!destroyed && active == tab && !tab.disposed && !"true".equals(result)) navigateBack();
            });
        } else navigateBack();
    }
    void navigateBack() {
        if (active != null && active.view.canGoBack()) active.view.goBack();
        else if (active != null && !active.url.startsWith(ORIGIN + "app/app.html")) close(active.id);
        else if (!chatServiceRequested || !moveTaskToBack(true)) super.onBackPressed();
    }
    @Override protected void onDestroy() {
        destroyed = true;
        syncChatService();
        if (systemObserver != null) getContentResolver().unregisterContentObserver(systemObserver);
        if (fileCallback != null) fileCallback.onReceiveValue(null);
        main.removeCallbacksAndMessages(null);
        if (packageDialog != null) packageDialog.dismiss();
        if (packages != null) packages.client.dispatcher().cancelAll();
        packageWorkers.shutdownNow();
        if (network != null) network.shutdown();
        for (WebView popup : popupViews) popup.destroy(); popupViews.clear();
        for (Tab t : tabs.values()) if (!t.disposed) {
            t.disposed = true; if (t.view.getParent() instanceof ViewGroup) ((ViewGroup) t.view.getParent()).removeView(t.view);
            t.view.destroy();
        }
        tabs.clear(); workers.shutdownNow(); ioWorkers.shutdownNow(); super.onDestroy();
    }
}
