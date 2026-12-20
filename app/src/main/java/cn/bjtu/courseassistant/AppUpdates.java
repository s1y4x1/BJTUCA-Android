package cn.bjtu.courseassistant;

import android.content.Context;
import android.content.pm.*;
import android.os.Build;
import okhttp3.*;
import java.io.*;
import java.util.*;
import java.util.regex.*;

/** Downloads an APK from the release source; installation remains an explicit Android system action. */
final class AppUpdates {
    final Context context;
    String latest() throws Exception {
        String repo = "s1y4x1/BJTUCA-Android";
        try (Response r = packages.get("https://api.github.com/repos/" + repo + "/releases/latest")) {
            org.json.JSONObject data = new org.json.JSONObject(r.body().string());
            String tag = data.getString("tag_name");
            if (!tag.matches("v\\d+\\.\\d+\\.\\d+")) throw new IOException("无效的 Android 发布版本");
            String expected = "https://github.com/" + repo + "/releases/download/" + tag + "/BJTUCA-" + tag + ".apk";
            org.json.JSONArray files = data.getJSONArray("assets");
            for (int i = 0; i < files.length(); i++)
                if (expected.equals(files.getJSONObject(i).optString("browser_download_url"))) return expected;
            throw new IOException("GitHub Release 缺少对应的 APK");
        }
    }
    final ExtensionPackages packages;
    AppUpdates(Context context, ExtensionPackages packages) { this.context = context; this.packages = packages; }
    String currentVersion() throws Exception { return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName; }
    static String advertisedVersion(String address) {
        HttpUrl url = HttpUrl.parse(address);
        if (url == null) return "";
        return versionFromFilename(url.pathSegments().get(url.pathSegments().size() - 1));
    }
    private static String versionFromFilename(String filename) {
        Matcher version = Pattern.compile("(?i)BJTUCA-v(\\d{1,5}(?:\\.\\d{1,5}){1,3})\\.apk").matcher(filename);
        return version.matches() ? version.group(1) : "";
    }
    boolean isCandidate(String address) {
        try {
            HttpUrl url = HttpUrl.parse(address); ExtensionPackages.requireTrusted(url);
            String filename = url.pathSegments().get(url.pathSegments().size() - 1);
            if (!filename.toLowerCase(Locale.ROOT).endsWith(".apk")) return false;
            String version = versionFromFilename(filename);
            return version.isEmpty() || ExtensionPackages.compareVersions(version, currentVersion()) > 0;
        } catch (Exception error) { return false; }
    }
    void validate(File file) throws Exception {
        PackageManager pm = context.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo archive = pm.getPackageArchiveInfo(file.getPath(), flags), installed = pm.getPackageInfo(context.getPackageName(), flags);
        if (archive == null || !context.getPackageName().equals(archive.packageName)) throw new IOException("下载的 APK 不是 BJTU 课程助手");
        long next = Build.VERSION.SDK_INT >= 28 ? archive.getLongVersionCode() : archive.versionCode;
        long current = Build.VERSION.SDK_INT >= 28 ? installed.getLongVersionCode() : installed.versionCode;
        if (next < current) throw new IOException("不能降级安装 APK（版本代码 " + current + " → " + next + "）");
        Signature[] actual = Build.VERSION.SDK_INT >= 28 && archive.signingInfo != null ? archive.signingInfo.getApkContentsSigners() : archive.signatures;
        Signature[] expected = Build.VERSION.SDK_INT >= 28 && installed.signingInfo != null ? installed.signingInfo.getApkContentsSigners() : installed.signatures;
        if (actual == null || expected == null || actual.length == 0 || !new HashSet<>(Arrays.asList(actual)).equals(new HashSet<>(Arrays.asList(expected))))
            throw new IOException("APK 签名与当前应用不一致，不能覆盖安装");
    }
    File download(String address, ExtensionPackages.Progress progress) throws Exception {
        File directory = new File(context.getCacheDir(), "apk-updates");
        if (!directory.exists() && !directory.mkdirs()) throw new IOException("无法创建应用更新缓存目录");
        File[] old = directory.listFiles(); if (old != null) for (File file : old) if (file.isFile()) file.delete();
        File file = File.createTempFile("BJTUCA-", ".apk", directory); boolean valid = false;
        try {
            progress.update("正在连接 APK 下载源…", 0, -1);
            try (Response response = packages.get(address); InputStream in = response.body().byteStream(); OutputStream out = new FileOutputStream(file)) {
                long total = response.body().contentLength(), done = 0;
                if (total > ExtensionPackages.MAX_DOWNLOAD) throw new IOException("APK 文件超过大小限制");
                byte[] buffer = new byte[65536]; int count;
                while ((count = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消下载");
                    done += count; if (done > ExtensionPackages.MAX_DOWNLOAD) throw new IOException("APK 文件超过大小限制");
                    out.write(buffer, 0, count); progress.update("正在下载 Android 应用更新…", done, total);
                }
                if (total >= 0 && done != total) throw new IOException("APK 下载不完整");
            }
            progress.update("正在检查 APK 包名、版本和签名…", 0, -1); validate(file); valid = true; return file;
        } finally { if (!valid) file.delete(); }
    }
}
