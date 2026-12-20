package cn.bjtu.courseassistant;

import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.URLUtil;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPInputStream;
import static cn.bjtu.courseassistant.MainActivity.*;
import okhttp3.*;
import okio.BufferedSink;

/** Native HTTP transport: shared WebView cookies, redirects, header rules and disk-backed uploads. */
final class NativeNetwork {
    final MainActivity app;
    final Map<Integer, JSONObject> rules = new ConcurrentHashMap<>();
    final Map<String, RequestBody> bodies = new ConcurrentHashMap<>();
    final Map<String, Call> connections = new ConcurrentHashMap<>();
    final OkHttpClient client = HttpTransport.client();
    final ResponseStore responses;
    volatile boolean closed;
    final String userAgent;
    final Map<String, JSONObject> knownCookies = new ConcurrentHashMap<>();
    final Set<String> origins = ConcurrentHashMap.newKeySet();
    static final class RequestBody { final int owner; final File file; volatile boolean cancelled; RequestBody(int owner, File file) { this.owner = owner; this.file = file; } }
    NativeNetwork(MainActivity app) {
        this.app = app;
        responses = new ResponseStore(app.getCacheDir());
        userAgent = android.webkit.WebSettings.getDefaultUserAgent(app);
        for (String origin : new String[]{"http://123.121.147.7:88", "http://123.121.147.7:8081", "https://sso.bjtu.edu.cn", "https://uc.bjtu.edu.cn", "https://mis.bjtu.edu.cn", "https://mail.bjtu.edu.cn", "https://aa.bjtu.edu.cn", "https://bksy.bjtu.edu.cn"}) origins.add(origin);
    }
    static boolean matches(String url, String pattern) {
        if (pattern.equals("<all_urls>")) return true;
        StringBuilder regex = new StringBuilder("^");
        String[] parts = pattern.split("\\*", -1);
        for (int i = 0; i < parts.length; i++) { if (i > 0) regex.append(".*"); regex.append(java.util.regex.Pattern.quote(parts[i])); }
        return url.matches(regex.append('$').toString());
    }
    URL url(String value) throws Exception {
        URL u = new URL(value);
        if (!u.getProtocol().equals("https") && !u.getProtocol().equals("http")) throw new IOException("只允许 HTTP(S) 请求");
        if (u.getUserInfo() != null) throw new IOException("URL 不允许包含凭据");
        u = HttpTransport.secureSsoUrl(HttpUrl.get(u)).url();
        origins.add(u.getProtocol() + "://" + u.getAuthority());
        return u;
    }
    Object handle(int owner, String op, JSONObject args) throws Exception {
        if (closed) throw new IOException("页面已关闭");
        if (op.startsWith("cookies.")) return cookies(op, args);
        if (op.equals("http.response.read")) {
            ResponseStore.Chunk chunk = responses.read(owner, args.getString("responseId"), args.optLong("offset"));
            return obj("data", Base64.encodeToString(chunk.bytes, Base64.NO_WRAP), "done", chunk.done);
        }
        if (op.equals("http.response.close")) { responses.close(owner, args.getString("responseId")); return null; }
        String id = args.getString("requestId");
        if (op.equals("http.begin")) { bodies.put(id, new RequestBody(owner, File.createTempFile("upload-", ".body", app.getCacheDir()))); return null; }
        RequestBody body = bodies.get(id);
        if ((op.equals("http.dispose") || op.equals("http.cancel")) && body == null) return null;
        if (body == null || body.owner != owner) throw new IOException("请求不存在或归属不匹配");
        if (op.equals("http.dispose")) { cleanup(id); return null; }
        if (op.equals("http.cancel")) { body.cancelled = true; Call c = connections.get(id); if (c != null) c.cancel(); cleanup(id); return null; }
        if (body.cancelled) throw new IOException("请求已取消");
        if (op.equals("http.body")) {
            synchronized (body) {
                if (body.cancelled || closed) throw new IOException("请求已取消");
                try (FileOutputStream out = new FileOutputStream(body.file, true)) { out.write(Base64.decode(args.getString("data"), Base64.DEFAULT)); }
            }
            return null;
        }
        if (!op.equals("http.send")) throw new IOException("未知网络操作");
        try { return send(id, body, args); }
        catch (Exception error) { emit("onErrorOccurred", obj("requestId", id, "url", args.optString("url"), "tabId", -1, "error", error.getClass().getSimpleName())); throw error; }
        finally { cleanup(id); }
    }
    void cleanup(String id) { connections.remove(id); RequestBody body = bodies.remove(id); if (body != null) synchronized (body) { body.cancelled = true; body.file.delete(); } }
    void emit(String event, JSONObject details) { app.broadcast("webRequest." + event, array(details)); }
    JSONObject details(String id, URL u, String method, int status) { return obj("requestId", id, "url", u.toString(), "method", method, "statusCode", status, "type", "xmlhttprequest", "tabId", -1, "timeStamp", System.currentTimeMillis()); }
    Object send(String id, RequestBody body, JSONObject args) throws Exception {
        URL target = url(args.getString("url")); String method = args.optString("method", "GET");
        JSONObject originalHeaders = args.optJSONObject("headers");
        boolean includeCookies = "include".equals(args.optString("credentials"));
        boolean hasBody = body.file.length() > 0;
        for (int hop = 0; hop < 16; hop++) {
            if (body.cancelled) throw new IOException("请求已取消");
            JSONObject detail = details(id, target, method, 0); emit("onBeforeRequest", detail);
            Request.Builder request = new Request.Builder().url(target).header("User-Agent", userAgent).header("Accept-Encoding", "gzip");
            if (originalHeaders != null) for (Iterator<String> it = originalHeaders.keys(); it.hasNext();) { String key = it.next(); if (!key.equalsIgnoreCase("content-length") && !key.equalsIgnoreCase("host")) request.header(key, originalHeaders.getString(key)); }
            if (includeCookies) { String cookie = CookieManager.getInstance().getCookie(target.toString()); if (cookie != null) request.header("Cookie", cookie); }
            applyRules(request, target.toString(), method);
            request.header("Connection", "close");
            okhttp3.RequestBody outgoing = null;
            if (!method.equals("GET") && !method.equals("HEAD") && (hasBody || method.equals("POST") || method.equals("PUT") || method.equals("PATCH"))) {
                outgoing = new okhttp3.RequestBody() {
                    @Override public MediaType contentType() { return null; }
                    @Override public long contentLength() { return body.file.length(); }
                    @Override public boolean isOneShot() { return true; }
                    @Override public void writeTo(BufferedSink sink) throws IOException {
                        try (InputStream in = new FileInputStream(body.file)) {
                            byte[] bytes = new byte[65536]; int n; long transferred = 0;
                            while ((n = in.read(bytes)) != -1) { if (body.cancelled) throw new IOException("上传已取消"); sink.write(bytes, 0, n); transferred += n; long sent = transferred;
                                app.main.post(() -> app.broadcast("http.uploadProgress", array(obj("requestId", id, "loaded", sent, "total", body.file.length())))); }
                        }
                    }
                };
            }
            request.method(method, outgoing);
            try (Response response = HttpTransport.execute(client, request.build(), call -> { connections.put(id, call); if (body.cancelled) call.cancel(); })) {
            int status = response.code();
            JSONArray rawHeaders = new JSONArray(); JSONObject responseHeaders = new JSONObject();
            for (Map.Entry<String, List<String>> h : response.headers().toMultimap().entrySet()) for (String value : h.getValue()) {
                rawHeaders.put(obj("name", h.getKey(), "value", value)); responseHeaders.put(h.getKey(), value);
                if (h.getKey().equalsIgnoreCase("Set-Cookie") && includeCookies) setCookie(target.toString(), value);
            }
            JSONObject received = details(id, target, method, status); received.put("responseHeaders", rawHeaders); emit("onHeadersReceived", received);
            if (status >= 300 && status <= 399 && response.header("Location") != null && status != 304) {
                if ("error".equals(args.optString("redirect"))) throw new IOException("请求发生重定向");
                if (!"manual".equals(args.optString("redirect"))) {
                    URL next = url(new URL(target, response.header("Location")).toString());
                    received.put("redirectUrl", next.toString()); emit("onBeforeRedirect", received);
                    if (!next.getAuthority().equals(target.getAuthority()) && originalHeaders != null) {
                        originalHeaders.remove("authorization"); originalHeaders.remove("Authorization"); originalHeaders.remove("Cookie"); originalHeaders.remove("cookie");
                    }
                    if (status == 303 || ((status == 301 || status == 302) && method.equals("POST"))) { method = "GET"; hasBody = false; }
                    target = next; continue;
                }
            }
            InputStream in = response.body() == null ? null : response.body().byteStream();
            if (in != null && "gzip".equalsIgnoreCase(response.header("Content-Encoding"))) in = new GZIPInputStream(in);
            String responseId;
            if (in != null) try (InputStream stream = in) {
                responseId = responses.store(body.owner, stream, 64L * 1024 * 1024, () -> body.cancelled);
            } else responseId = responses.store(body.owner, null, 0, () -> body.cancelled);
            responseHeaders.remove("Content-Encoding"); responseHeaders.remove("content-encoding"); responseHeaders.remove("Content-Length"); responseHeaders.remove("content-length");
            emit("onCompleted", received);
            return obj("status", status, "url", target.toString(), "headers", responseHeaders, "responseId", responseId);
            } catch (IOException error) {
                throw new IOException("网络请求失败（" + method + " " + target.getHost() + target.getPath() + "）：" + error.getMessage(), error);
            }
        }
        throw new IOException("重定向次数过多");
    }
    void setCookie(String target, String value) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        app.main.post(() -> CookieManager.getInstance().setCookie(target, value, ok -> latch.countDown()));
        if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("Cookie 同步超时");
        for (HttpCookie cookie : HttpCookie.parse(value)) {
            URL u = new URL(target); String domain = cookie.getDomain() == null ? u.getHost() : cookie.getDomain();
            String path = cookie.getPath() == null ? defaultPath(u.getPath()) : cookie.getPath();
            JSONObject info = obj("name", cookie.getName(), "value", cookie.getValue(), "domain", domain, "path", path, "secure", cookie.getSecure(), "httpOnly", cookie.isHttpOnly(), "hostOnly", cookie.getDomain() == null, "session", cookie.getMaxAge() < 0, "storeId", "0");
            info.put("sourceUrl", u.getProtocol() + "://" + u.getAuthority() + path);
            String key = domain + path + ":" + cookie.getName();
            if (cookie.getMaxAge() == 0) knownCookies.remove(key); else knownCookies.put(key, info);
            app.main.post(() -> app.broadcast("cookies.onChanged", array(obj("removed", cookie.getMaxAge() == 0, "cookie", info, "cause", "explicit"))));
        }
    }
    void closeOwner(int owner) {
        for (Map.Entry<String, RequestBody> entry : bodies.entrySet()) if (entry.getValue().owner == owner) {
            entry.getValue().cancelled = true;
            Call call = connections.get(entry.getKey()); if (call != null) call.cancel();
            cleanup(entry.getKey());
        }
        responses.closeOwner(owner);
    }
    void shutdown() {
        closed = true;
        for (Call call : connections.values()) call.cancel();
        for (String id : new ArrayList<>(bodies.keySet())) cleanup(id);
        responses.closeAll(); client.dispatcher().executorService().shutdown(); client.connectionPool().evictAll();
    }
    String defaultPath(String path) { int index = path.lastIndexOf('/'); return index <= 0 ? "/" : path.substring(0, index + 1); }
    Object cookies(String op, JSONObject args) throws Exception {
        if (op.equals("cookies.set")) {
            String target = url(args.getString("url")).toString();
            String value = args.getString("name") + "=" + args.optString("value") + "; Path=" + args.optString("path", "/");
            if (args.has("domain")) value += "; Domain=" + args.getString("domain");
            if (args.optBoolean("secure")) value += "; Secure";
            if (args.optBoolean("httpOnly")) value += "; HttpOnly";
            if (args.has("expirationDate")) value += "; Max-Age=" + Math.max(0, (long) args.getDouble("expirationDate") - System.currentTimeMillis() / 1000);
            setCookie(target, value); return obj("name", args.optString("name"), "value", args.optString("value"));
        }
        if (op.equals("cookies.remove")) {
            URL target = url(args.getString("url")); String path = target.getPath().isEmpty() ? "/" : target.getPath();
            List<JSONObject> descriptors = new ArrayList<>(knownCookies.values());
            setCookie(target.toString(), args.getString("name") + "=; Max-Age=0; Path=" + path);
            for (JSONObject known : descriptors) {
                if (known.optString("name").equals(args.getString("name")) && target.getHost().endsWith(known.optString("domain").replaceFirst("^\\.", "")) && known.optString("path").equals(path))
                    setCookie(target.toString(), args.getString("name") + "=; Max-Age=0; Domain=" + known.getString("domain") + "; Path=" + path);
            }
            return obj("url", target.toString(), "name", args.getString("name"));
        }
        Set<String> targets = new HashSet<>();
        if (args.has("url")) targets.add(url(args.getString("url")).toString());
        else {
            targets.addAll(origins);
            for (JSONObject known : knownCookies.values()) if (known.has("sourceUrl")) targets.add(known.getString("sourceUrl"));
            // Login cookies often have /ve/ scope, including cookies set by a browser tab.
            targets.add("http://123.121.147.7:88/ve/");
        }
        String filterDomain = args.optString("domain").replaceFirst("^\\.", "");
        JSONArray found = new JSONArray(); Set<String> seen = new HashSet<>();
        for (String target : targets) {
            URL u = new URL(target); if (!filterDomain.isEmpty() && !u.getHost().equals(filterDomain) && !u.getHost().endsWith("." + filterDomain)) continue;
            String raw = CookieManager.getInstance().getCookie(target + (u.getPath().isEmpty() ? "/" : "")); if (raw == null) continue;
            for (String pair : raw.split(";\\s*")) { int split = pair.indexOf('='); if (split < 0) continue;
                String name = pair.substring(0, split), value = pair.substring(split + 1);
                if (args.has("name") && !args.getString("name").equals(name)) continue;
                JSONObject descriptor = null;
                for (JSONObject known : knownCookies.values()) if (known.optString("name").equals(name) && known.optString("value").equals(value) && u.getHost().endsWith(known.optString("domain").replaceFirst("^\\.", ""))) { descriptor = known; break; }
                if (descriptor == null) descriptor = obj("name", name, "value", value, "domain", u.getHost(), "path", "/", "secure", u.getProtocol().equals("https"), "httpOnly", false, "session", true, "hostOnly", true, "storeId", "0");
                String key = descriptor.optString("domain") + descriptor.optString("path") + ":" + name;
                if (seen.add(key)) found.put(descriptor);
            }
        }
        if (op.equals("cookies.get")) return found.length() == 0 ? null : found.get(0);
        return found;
    }
    void updateRules(JSONObject args) throws JSONException {
        JSONArray remove = args.optJSONArray("removeRuleIds"), add = args.optJSONArray("addRules");
        if (remove != null) for (int i = 0; i < remove.length(); i++) rules.remove(remove.getInt(i));
        if (add != null) for (int i = 0; i < add.length(); i++) { JSONObject rule = add.getJSONObject(i); rules.put(rule.getInt("id"), rule); }
    }
    void applyRules(Request.Builder c, String url, String method) throws Exception {
        List<JSONObject> sorted = new ArrayList<>(rules.values()); sorted.sort(Comparator.comparingInt(r -> r.optInt("priority", 1)));
        for (JSONObject rule : sorted) {
            JSONObject condition = rule.getJSONObject("condition");
            if (condition.has("regexFilter") && !java.util.regex.Pattern.compile(condition.getString("regexFilter")).matcher(url).find()) continue;
            if (condition.has("urlFilter")) { String pattern = condition.getString("urlFilter"); boolean start = pattern.startsWith("|"), end = pattern.endsWith("|"); String clean = pattern.replaceAll("^\\|+|\\|+$", ""); if (start && !url.startsWith(clean) || end && !url.endsWith(clean) || !start && !end && !url.contains(clean)) continue; }
            JSONArray methods = condition.optJSONArray("requestMethods"); if (methods != null && !methods.toString().toLowerCase(Locale.ROOT).contains('"' + method.toLowerCase(Locale.ROOT) + '"')) continue;
            JSONArray headers = rule.getJSONObject("action").optJSONArray("requestHeaders");
            if (headers != null) for (int i = 0; i < headers.length(); i++) { JSONObject h = headers.getJSONObject(i); String name = h.getString("header"); if (h.optString("operation").equals("append")) c.addHeader(name, h.optString("value")); else if (h.optString("operation").equals("remove")) c.removeHeader(name); else c.header(name, h.optString("value")); }
        }
    }
    long download(JSONObject args) throws Exception {
        String target = url(args.getString("url")).toString();
        String filename = args.optString("filename", URLUtil.guessFileName(target, null, null)).replace('\\', '/'); filename = filename.substring(filename.lastIndexOf('/') + 1);
        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(target));
        String cookies = CookieManager.getInstance().getCookie(target); if (cookies != null) request.addRequestHeader("Cookie", cookies);
        JSONArray headers = args.optJSONArray("headers"); if (headers != null) for (int i = 0; i < headers.length(); i++) { JSONObject h = headers.getJSONObject(i); request.addRequestHeader(h.getString("name"), h.getString("value")); }
        request.setTitle(filename); request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename.isEmpty() ? "download" : filename);
        long id = ((DownloadManager) app.getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(request);
        app.main.postDelayed(new Runnable() { public void run() {
            try {
                JSONObject info = downloadInfo(id); String state = info.optString("state");
                app.broadcast("downloads.onChanged", array(obj("id", id, "state", obj("current", state), "bytesReceived", obj("current", info.optLong("bytesReceived")))));
                if (state.equals("in_progress")) app.main.postDelayed(this, 1000);
            } catch (Exception e) { app.log("下载状态：" + e); }
        } }, 1000);
        return id;
    }
    JSONObject downloadInfo(long id) throws Exception {
        DownloadManager manager = (DownloadManager) app.getSystemService(Context.DOWNLOAD_SERVICE);
        try (android.database.Cursor cursor = manager.query(new DownloadManager.Query().setFilterById(id))) {
            if (!cursor.moveToFirst()) return obj("id", id, "state", "interrupted");
            int status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
            return obj("id", id, "state", status == DownloadManager.STATUS_SUCCESSFUL ? "complete" : status == DownloadManager.STATUS_FAILED ? "interrupted" : "in_progress",
                "bytesReceived", cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                "totalBytes", cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)));
        }
    }
}
