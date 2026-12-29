package cn.bjtu.courseassistant;

import android.content.Context;
import android.util.AtomicFile;
import org.json.*;
import okhttp3.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Trusted HTTPS release acquisition and transactional installation, independent of WebView pages. */
final class ExtensionPackages {
    static final String RELEASE_URL = "https://s1y4x1.github.io/release.json";
    static final long MAX_DOWNLOAD = 256L * 1024 * 1024;
    interface Progress { void update(String stage, long completed, long total); }
    final Context context;
    final File root;
    final AtomicFile marker;
    final OkHttpClient client;
    ExtensionPackages(Context context) {
        this.context = context.getApplicationContext(); root = new File(context.getFilesDir(), "extensions");
        marker = new AtomicFile(new File(root, "active.json"));
        client = new OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES).followRedirects(false).followSslRedirects(false).build();
    }
    synchronized JSONObject state() throws Exception {
        if (!marker.getBaseFile().exists() && !new File(marker.getBaseFile().getPath() + ".bak").exists()) return new JSONObject();
        try (InputStream in = marker.openRead()) { return new JSONObject(new String(MainActivity.read(in), StandardCharsets.UTF_8)); }
    }
    synchronized void save(JSONObject value) throws Exception {
        if (!root.exists() && !root.mkdirs()) throw new IOException("无法建立扩展安装目录");
        FileOutputStream out = null;
        try { out = marker.startWrite(); out.write(value.toString().getBytes(StandardCharsets.UTF_8)); marker.finishWrite(out); }
        catch (Exception error) { if (out != null) marker.failWrite(out); throw error; }
    }
    File slot(String id) throws IOException {
        if (!id.matches("[0-9a-f-]{36}")) throw new IOException("扩展安装记录无效");
        return new File(root, id);
    }
    String adapterVersion() {
        try {
            android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return String.valueOf(android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode);
        } catch (Exception error) { return ""; }
    }
    synchronized boolean refreshAdapter(File source) throws Exception {
        JSONObject old = state();
        String version = adapterVersion();
        if (old.optBoolean("pending") || !source.getName().equals(old.optString("current"))
            || version.isEmpty() || version.equals(old.optString("adapterVersion"))
            || version.equals(old.optString("failedAdapter"))) return false;
        File directory = slot(UUID.randomUUID().toString());
        boolean activated = false;
        try {
            ExtensionAdapter.copyLocal(source, directory);
            adapt(directory, manifest(source), true);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消适配");
            old.put("previous", source.getName()).put("current", directory.getName())
                .put("previousAdapter", old.optString("adapterVersion")).put("adapterVersion", version)
                .put("localRefresh", true).put("pending", true).put("attempted", false);
            save(old);
            activated = true;
            return true;
        } finally {
            if (!activated && directory.exists()) ExtensionArchive.removeTree(root, directory);
        }
    }
    synchronized File startVersion() throws Exception {
        JSONObject value = state();
        if (value.optBoolean("pending") && value.optBoolean("attempted")) {
            String previous = value.optString("previous");
            if (value.optBoolean("localRefresh")) value.put("failedAdapter", value.optString("adapterVersion"));
            else value.put("failedVersion", value.optString("version"));
            value.put("adapterVersion", value.optString("previousAdapter"));
            value.remove("localRefresh");
            value.put("current", previous); value.put("previous", ""); value.put("pending", false); value.put("attempted", false);
            if (!previous.isEmpty()) value.put("version", manifest(slot(previous)).getString("version"));
            save(value);
        }
        String id = value.optString("current");
        if (id.isEmpty()) return null;
        File directory = slot(id);
        manifest(directory);
        if (value.optBoolean("pending")) { value.put("attempted", true); save(value); }
        return directory;
    }
    synchronized void confirmStarted(File directory) throws Exception {
        JSONObject value = state();
        if (directory.getName().equals(value.optString("current"))) {
            value.put("pending", false); value.put("attempted", false); save(value);
        }
    }
    static JSONObject manifest(File directory) throws Exception {
        JSONObject value = new JSONObject(ExtensionAdapter.read(directory, "manifest.json"));
        if (!value.optString("version").matches("\\d{1,5}(?:\\.\\d{1,5}){1,3}")) throw new IOException("扩展版本号无效");
        if (!new File(directory, "app/app.html").isFile() || !new File(directory, "android/background.html").isFile()) throw new IOException("扩展安装不完整");
        return value;
    }
    static void requireTrusted(HttpUrl url) throws IOException {
        if (url == null || !url.isHttps() || url.port() != 443 || !url.username().isEmpty() || !url.password().isEmpty()
            || !Arrays.asList("s1y4x1.github.io", "github.com", "codeload.github.com", "api.github.com", "release-assets.githubusercontent.com").contains(url.host()))
            throw new IOException("扩展下载地址不是受信任的 HTTPS 更新源");
    }
    Response get(String address) throws Exception {
        HttpUrl url = HttpUrl.parse(address); requireTrusted(url);
        for (int redirects = 0; redirects < 6; redirects++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消下载");
            Response response = client.newCall(new Request.Builder().url(url).header("Cache-Control", "no-cache").build()).execute();
            if (response.code() >= 300 && response.code() < 400) {
                String location = response.header("Location"); response.close();
                url = location == null ? null : url.resolve(location); requireTrusted(url); continue;
            }
            if (!response.isSuccessful() || response.body() == null) { int code = response.code(); response.close(); throw new IOException("更新源返回 HTTP " + code); }
            return response;
        }
        throw new IOException("更新源重定向次数过多");
    }
    JSONObject check() throws Exception {
        try (Response response = get(RELEASE_URL); InputStream in = response.body().byteStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] buffer = new byte[16384]; int count;
            while ((count = in.read(buffer)) != -1) { if (out.size() + count > 2 * 1024 * 1024) throw new IOException("版本说明过大"); out.write(buffer, 0, count); }
            JSONObject release = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            if (!release.optString("ver").matches("\\d{1,5}(?:\\.\\d{1,5}){1,3}")) throw new IOException("版本说明缺少合法 ver");
            requireTrusted(HttpUrl.parse(release.getString("url"))); return release;
        }
    }
    void install(JSONObject release, Progress progress) throws Exception {
        if (!root.exists() && !root.mkdirs()) throw new IOException("无法建立扩展安装目录");
        File directory = slot(UUID.randomUUID().toString());
        File download = File.createTempFile("extension-", ".zip", context.getCacheDir()); boolean activated = false;
        try {
            progress.update("正在连接扩展更新源…", 0, -1);
            try (Response response = get(release.getString("url")); InputStream in = response.body().byteStream(); OutputStream out = new FileOutputStream(download)) {
                long total = response.body().contentLength(), completed = 0;
                if (total > MAX_DOWNLOAD) throw new IOException("扩展包超过 256 MiB 限制");
                byte[] buffer = new byte[65536]; int count;
                while ((count = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消下载");
                    completed += count; if (completed > MAX_DOWNLOAD) throw new IOException("扩展包超过 256 MiB 限制");
                    out.write(buffer, 0, count); progress.update("正在下载扩展压缩包…", completed, total);
                }
                if (total >= 0 && completed != total) throw new IOException("扩展包下载不完整");
            }
            progress.update("正在解压扩展文件…", 0, -1);
            ExtensionArchive.extract(download, directory, (done, total) -> progress.update("正在解压扩展文件…", done, total));
            JSONObject manifest = new JSONObject(ExtensionAdapter.read(directory, "manifest.json"));
            if (!release.getString("ver").equals(manifest.optString("version"))) throw new IOException("压缩包版本与版本说明不一致，请稍后重试");
            progress.update("正在适配 Android 运行层…", 0, -1);
            adapt(directory, manifest, false);
            String current = state().optString("current");
            if (!current.isEmpty()) ExtensionAdapter.copyComponents(slot(current), directory);
            synchronized (this) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消安装");
                JSONObject old = state();
                if (old.optBoolean("pending") || !current.equals(old.optString("current"))) throw new IOException("当前版本尚未完成启动验证，请先重新打开应用");
                JSONObject next = new JSONObject().put("current", directory.getName()).put("previous", current)
                    .put("pending", true).put("attempted", false).put("version", release.getString("ver")).put("installedAt", System.currentTimeMillis())
                    .put("previousAdapter", old.optString("adapterVersion")).put("adapterVersion", adapterVersion());
                save(next); activated = true;
            }
            progress.update("扩展安装完成", 1, 1);
        } finally {
            if (download.exists()) download.delete();
            if (!activated && directory.exists()) ExtensionArchive.removeTree(root, directory);
        }
    }
    private void adapt(File directory, JSONObject manifest, boolean refresh) throws Exception {
        for (String name : context.getAssets().list("android")) {
            File target = new File(directory, "android/" + name); target.getParentFile().mkdirs();
            try (InputStream in = context.getAssets().open("android/" + name); OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[65536]; int count; while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
            }
        }
        JSONArray patchJson;
        try (InputStream in = context.getAssets().open("adapter/patches.json")) { patchJson = new JSONArray(new String(MainActivity.read(in), StandardCharsets.UTF_8)); }
        List<String[]> patches = new ArrayList<>();
        for (int i = 0; i < patchJson.length(); i++) { JSONArray row = patchJson.getJSONArray(i); patches.add(new String[]{row.getString(0), row.getString(1), row.getString(2)}); }
        ExtensionAdapter.adapt(directory, patches, refresh);
        manifest.put("androidModules", new JSONArray(Arrays.asList(ExtensionAdapter.MODULES)));
        ExtensionAdapter.write(directory, "manifest.json", manifest.toString()); manifest(directory);
    }
    synchronized void prune() throws Exception {
        JSONObject value = state(); File[] files = root.listFiles(); if (files == null) return;
        for (File file : files) if (file.isDirectory() && file.getName().matches("[0-9a-f-]{36}")
            && !file.getName().equals(value.optString("current")) && !file.getName().equals(value.optString("previous"))) ExtensionArchive.removeTree(root, file);
    }
    static int compareVersions(String a, String b) {
        String[] left = a.split("\\."), right = b.split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int compared = Long.compare(i < left.length ? Long.parseLong(left[i]) : 0, i < right.length ? Long.parseLong(right[i]) : 0);
            if (compared != 0) return compared;
        }
        return 0;
    }
}
