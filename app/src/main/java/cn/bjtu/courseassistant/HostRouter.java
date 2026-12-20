package cn.bjtu.courseassistant;

import android.app.*;
import android.content.*;
import org.json.*;
import java.util.*;
import static cn.bjtu.courseassistant.MainActivity.*;

final class HostRouter {
    final MainActivity app;
    final Map<String, Pending> messages = new HashMap<>(), scripts = new HashMap<>();
    final Map<String, Port> ports = new HashMap<>();
    final Map<String, JSONObject> alarms = new HashMap<>(), notifications = new HashMap<>(), registeredScripts = new HashMap<>();
    final Map<String, Runnable> alarmJobs = new HashMap<>();
    final List<Runnable> afterBackground = new ArrayList<>();
    static final class Pending { final Tab tab; final String id; boolean claimed; Pending(Tab tab, String id) { this.tab = tab; this.id = id; } }
    static final class Port { Tab first, second; Port(Tab first, Tab second) { this.first = first; this.second = second; } }
    HostRouter(MainActivity app) { this.app = app; }
    private synchronized long component(String op, JSONObject args) throws Exception {
        String path = args.getString("path");
        boolean core = path.equals("modules/captcha/vendor/tesseract-core-simd.wasm.js");
        boolean folder = path.equals("UI/vendor/katex") || path.equals("UI/vendor/highlight");
        boolean file = core || path.matches("UI/vendor/(katex/(katex\\.min\\.(js|css)|fonts/[A-Za-z0-9_-]+\\.(woff2?|ttf))|highlight/(highlight\\.min\\.js|languages/powershell\\.min\\.js)|(katex|highlight)/LICENSE(\\.[a-zA-Z]+)?)");
        // Android may expose the app directory through an alias (e.g. /data/data).
        java.io.File root = app.extensionDirectory.getCanonicalFile();
        java.io.File target = new java.io.File(root, path);
        if (!(file || folder) || !target.getCanonicalFile().equals(target.getAbsoluteFile()))
            throw new java.io.IOException("不支持的组件路径：" + path);
        if (op.equals("component.remove") && (core || folder)) {
            ExtensionArchive.removeTree(root, target);
            return 0;
        }
        if (op.equals("component.size") && folder) {
            if (!target.exists()) return 0;
            try (java.util.stream.Stream<java.nio.file.Path> paths = java.nio.file.Files.walk(target.toPath())) {
                return paths.map(java.nio.file.Path::toFile).filter(java.io.File::isFile).mapToLong(java.io.File::length).sum();
            }
        }
        if (!op.equals("component.write") || !file) throw new java.io.IOException("无效组件操作");
        java.nio.file.Files.createDirectories(target.getParentFile().toPath());
        java.io.File temp = new java.io.File(target.getPath() + ".part");
        long offset = args.getLong("offset");
        byte[] chunk = android.util.Base64.decode(args.getString("data"), android.util.Base64.DEFAULT);
        if (offset < 0 || (offset != 0 && offset != temp.length()) || offset + chunk.length > 16 * 1024 * 1024)
            throw new java.io.IOException("组件分块长度异常");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(temp, offset != 0)) { out.write(chunk); }
        if (args.getBoolean("last")) java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return chunk.length;
    }
    void dispatch(Tab tab, String id, String op, JSONObject args) {
        if (app.destroyed || tab.disposed) return;
        try {
            Object value = null;
            if (op.startsWith("component.") && tab.trusted) {
                app.ioWorkers.execute(() -> {
                    try { app.result(tab,id,component(op,args),null); }
                    catch (Exception e) { app.result(tab,id,null,e.toString()); }
                });
                return;
            }
            // Cancellation must not wait behind three blocked network calls in the worker queue.
            if (op.equals("http.cancel")) { app.result(tab, id, app.network.handle(tab.id, op, args), null); return; }
            if (op.startsWith("http.") || op.startsWith("cookies.")) {
                java.util.concurrent.ExecutorService executor = op.equals("http.send") || op.startsWith("cookies.") ? app.workers : app.ioWorkers;
                executor.execute(() -> { try { app.result(tab, id, app.network.handle(tab.id, op, args), null); } catch (Exception e) { app.result(tab, id, null, e.getMessage()); } }); return;
            }
            switch (op) {
                case "background.ready": app.backgroundReady = true; app.syncChatService(); app.extensionStarted(); for (Runnable job : afterBackground) job.run(); afterBackground.clear(); app.home(); break;
                case "app.ready":
                    if (!tab.trusted || !tab.url.startsWith(ORIGIN + "app/app.html")) throw new Exception("仅课程工作台可确认启动");
                    app.appReady = true; app.extensionStarted(); break;
                case "log": app.log(args.optString("message")); break;
                case "storage.set": case "storage.remove": case "storage.clear": {
                    String area = args.optString("area", "local"); JSONObject data = "session".equals(area) ? app.session : "sync".equals(area) ? app.sync : app.storage, changes = new JSONObject();
                    if (op.equals("storage.set")) { JSONObject vals = args.getJSONObject("values"); for (Iterator<String> it = vals.keys(); it.hasNext();) { String k = it.next(); changes.put(k, obj("oldValue", data.opt(k), "newValue", vals.get(k))); data.put(k, vals.get(k)); } }
                    else { JSONArray keys = op.equals("storage.clear") ? data.names() : args.getJSONArray("keys"); if (keys != null) for (int i = 0; i < keys.length(); i++) { String k = keys.getString(i); if (data.has(k)) { changes.put(k, obj("oldValue", data.get(k))); data.remove(k); } } }
                    if (area.equals("local")) {
                        if (changes.has("chatroomBackgroundEnabled")) {
                            if (!data.has("chatroomBackgroundEnabled")) {
                                data.put("chatroomBackgroundEnabled", false);
                                changes.getJSONObject("chatroomBackgroundEnabled").put("newValue", false);
                            }
                            app.syncChatService();
                        }
                        app.getPreferences(0).edit().putString("storage", app.storage.toString()).apply();
                    }
                    app.refreshBootState(); app.applyNativeAppearance();
                    app.broadcast("storage.onChanged", array(changes, area)); break;
                }
                case "message.send": {
                    String key = UUID.randomUUID().toString(); messages.put(key, new Pending(tab, id));
                    Runnable route = () -> {
                        // Only the shared background WebView hosts the offscreen chat engine.
                        boolean engine = tab == app.background && args.optBoolean("chatEngine");
                        String senderUrl = engine ? ORIGIN + "modules/chatroom/chat.html?background=1" : tab.url;
                        JSONObject packet = obj("type", "message", "key", key, "exclude", args.opt("contextId"), "message", args.opt("message"), "sender", obj("id", "bjtu-android", "url", senderUrl, "frameId", engine ? 1 : 0, "tab", app.info(tab)));
                        if (args.has("tabId")) app.send(app.tabs.get(args.optInt("tabId")), packet);
                        else for (Tab target : app.tabs.values()) if (target.trusted) app.send(target, packet);
                    };
                    if (tab.id != 0 && !app.backgroundReady) afterBackground.add(route); else route.run();
                    app.main.postDelayed(() -> { Pending p = messages.remove(key); if (p != null) app.result(p.tab, p.id, null, "后台消息超时"); }, 60000); return;
                }
                case "message.reply": {
                    String key = args.getString("key");
                    if (!args.optBoolean("handled")) { app.main.postDelayed(() -> { Pending p = messages.get(key); if (p != null && !p.claimed) { messages.remove(key); app.result(p.tab, p.id, null, null); } }, 500); }
                    else { Pending p = messages.remove(key); if (p != null) app.result(p.tab, p.id, args.opt("value"), null); } break;
                }
                case "message.claim": { Pending p = messages.get(args.getString("key")); if (p != null) p.claimed = true; break; }
                case "port.connect": { String key = args.getString("portId"); ports.put(key, new Port(tab, app.background)); app.send(app.background, obj("type", "port.connect", "portId", key, "name", args.optString("name"), "sender", obj("id", "bjtu-android", "url", tab.url, "tab", app.info(tab)))); break; }
                case "port.message": case "port.disconnect": { String key = args.getString("portId"); Port p = ports.get(key); if (p != null) { app.send(tab == p.first ? p.second : p.first, obj("type", "event", "name", "port." + key + (op.endsWith("message") ? ".message" : ".disconnect"), "args", array(args.opt("message")))); if (op.endsWith("disconnect")) ports.remove(key); } break; }
                case "tabs.create": value = app.info(app.open(args.optString("url", ORIGIN + "app/app.html"), args.optBoolean("active", true))); break;
                case "tabs.get": { Tab t = app.tabs.get(args.getInt("id")); if (t == null) throw new Exception("页面已关闭"); value = app.info(t); break; }
                case "tabs.query": {
                    JSONArray found = new JSONArray();
                    for (Tab t : app.tabs.values()) {
                        if (t.id == 0 || args.has("active") && args.optBoolean("active") != (app.active == t)) continue;
                        Object patterns = args.opt("url"); if (patterns != null) { JSONArray ps = patterns instanceof JSONArray ? (JSONArray) patterns : array(patterns); boolean match = false; for (int i = 0; i < ps.length(); i++) if (NativeNetwork.matches(t.url, ps.getString(i))) match = true; if (!match) continue; }
                        found.put(app.info(t));
                    } value = found; break;
                }
                case "tabs.update": { Tab t = app.tabs.get(args.optInt("id", app.active == null ? 0 : app.active.id)); if (t == null) throw new Exception("页面已关闭"); if (args.has("url")) { String url = args.getString("url"); if (t.trusted != url.startsWith(ORIGIN)) { value = app.info(app.open(url, true)); break; } t.view.loadUrl(url); } if (args.optBoolean("active")) app.select(t); value = app.info(t); break; }
                case "tabs.remove": { JSONArray ids = args.getJSONArray("ids"); for (int i = 0; i < ids.length(); i++) app.close(ids.getInt(i)); break; }
                case "tabs.reload": { Tab t = app.tabs.get(args.optInt("id")); if (t != null) t.view.reload(); break; }
                case "script.execute": {
                    Tab target = app.tabs.get(args.getJSONObject("target").getInt("tabId")); if (target == null) throw new Exception("注入目标页面已关闭");
                    String key = UUID.randomUUID().toString(); scripts.put(key, new Pending(tab, id));
                    target.view.evaluateJavascript("Promise.resolve().then(()=> (0,eval)(" + JSONObject.quote(args.optString("code")) + ")).then(value=>console.log(" + JSONObject.quote(target.token) + "+JSON.stringify({key:" + JSONObject.quote(key) + ",value})),error=>console.log(" + JSONObject.quote(target.token) + "+JSON.stringify({key:" + JSONObject.quote(key) + ",error:String(error)})))", null);
                    app.main.postDelayed(() -> { Pending p = scripts.remove(key); if (p != null) app.result(p.tab, p.id, null, "页面脚本执行超时"); }, 45000); return;
                }
                case "scripts.register": { if (args.getJSONArray("scripts").length() > 0) throw new Exception("此 Android 版本不自动注册网页注入脚本"); break; }
                case "scripts.list": value = new JSONArray(registeredScripts.values()); break;
                case "scripts.remove": { JSONArray a = args.optJSONArray("ids"); if (a == null) registeredScripts.clear(); else for (int i = 0; i < a.length(); i++) registeredScripts.remove(a.getString(i)); break; }
                case "rules.update": app.network.updateRules(args); break;
                case "rules.list": value = new JSONArray(app.network.rules.values()); break;
                case "alarm.create": {
                    String name = args.getString("name"); Runnable old = alarmJobs.remove(name); if (old != null) app.main.removeCallbacks(old); alarms.put(name, args);
                    double delay = args.has("when") ? args.optDouble("when") - System.currentTimeMillis() : args.optDouble("delayInMinutes", args.optDouble("periodInMinutes", 1)) * 60000;
                    Runnable job = new Runnable() { public void run() { app.broadcast("alarms.onAlarm", array(obj("name", name, "scheduledTime", System.currentTimeMillis()))); double period = args.optDouble("periodInMinutes"); if (period > 0) app.main.postDelayed(this, (long) (period * 60000)); else { alarms.remove(name); alarmJobs.remove(name); } } };
                    alarmJobs.put(name, job); app.main.postDelayed(job, Math.max(1000, (long) delay)); break;
                }
                case "alarm.clear": { String name = args.getString("name"); Runnable job = alarmJobs.remove(name); if (job != null) app.main.removeCallbacks(job); value = alarms.remove(name) != null; break; }
                case "alarm.get": value = alarms.get(args.getString("name")); break;
                case "alarm.list": value = new JSONArray(alarms.values()); break;
                case "notification.create": {
                    String key = args.optString("id", UUID.randomUUID().toString()); JSONObject options = args.getJSONObject("options"); notifications.put(key, options);
                    NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
                    boolean chat = key.startsWith("bjtuca-chatroom-");
                    String channel = chat ? "chat-messages" : "course";
                    nm.createNotificationChannel(new NotificationChannel(channel, chat ? "聊天室消息" : "课程、成绩及邮件提醒", NotificationManager.IMPORTANCE_DEFAULT));
                    Intent click = new Intent(app, MainActivity.class).putExtra("notificationId", key).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    Notification n = new Notification.Builder(app, channel).setSmallIcon(cn.bjtu.courseassistant.R.drawable.extension_icon)
                        .setLargeIcon(android.graphics.BitmapFactory.decodeResource(app.getResources(), cn.bjtu.courseassistant.R.drawable.extension_icon))
                        .setContentTitle(options.optString("title", "课程助手")).setContentText(options.optString("message")).setStyle(new Notification.BigTextStyle().bigText(options.optString("message"))).setAutoCancel(true).setContentIntent(PendingIntent.getActivity(app, key.hashCode(), click, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build();
                    nm.notify(key.hashCode(), n); value = key; break;
                }
                case "notification.clear": { String key = args.getString("id"); ((NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(key.hashCode()); value = notifications.remove(key) != null; break; }
                case "notification.list": value = new JSONObject(notifications); break;
                case "download.start": value = app.network.download(args); break;
                case "download.search": value = array(app.network.downloadInfo(args.getLong("id"))); break;
                case "download.cancel": ((DownloadManager) app.getSystemService(Context.DOWNLOAD_SERVICE)).remove(args.getLong("id")); break;
                case "file.save": {
                    if (app.savePending != null) throw new Exception("请先完成当前保存操作");
                    NativeNetwork.RequestBody body = app.network.bodies.get(args.getString("requestId"));
                    if (body == null || body.owner != tab.id) throw new Exception("导出文件不存在");
                    app.savePending = new Pending(tab, id); app.saveRequestId = args.getString("requestId");
                    app.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(args.optString("mime", "application/octet-stream")).putExtra(Intent.EXTRA_TITLE, args.optString("filename", "export")), 1002); return;
                }
                case "clipboard.set": ((android.content.ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("课程助手", args.optString("text"))); break;
                case "clipboard.get": { android.content.ClipboardManager cb = (android.content.ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE); value = cb.hasPrimaryClip() ? cb.getPrimaryClip().getItemAt(0).coerceToText(app).toString() : ""; break; }
                case "clipboard.read": {
                    ClipData clip = ((android.content.ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE)).getPrimaryClip();
                    app.ioWorkers.execute(() -> {
                        try { app.result(tab, id, ClipboardAccess.read(app, clip), null); }
                        catch (Exception error) { app.result(tab, id, null, error.getMessage()); }
                    }); return;
                }
                case "runtime.contexts": { JSONArray a = new JSONArray(); for (Tab t : app.tabs.values()) if (t.trusted) a.put(obj("contextType", t.id == 0 ? "BACKGROUND" : "TAB", "documentUrl", t.url, "tabId", t.id)); value = a; break; }
                case "action.set": break; // Desktop toolbar metadata has no Android equivalent.
                default: throw new Exception("Android 尚未实现接口：" + op);
            }
            app.result(tab, id, value, null);
        } catch (java.util.concurrent.RejectedExecutionException busy) { app.result(tab, id, null, "网络任务过多或页面已关闭，请稍后重试"); }
        catch (Exception error) { app.result(tab, id, null, error.getMessage()); app.log(op + ": " + error); }
    }
    void scriptResult(String json) {
        try { JSONObject data = new JSONObject(json); Pending p = scripts.remove(data.getString("key"));
            if (p != null) app.result(p.tab, p.id, data.has("error") ? null : array(obj("frameId", 0, "result", data.opt("value"))), data.optString("error", null));
        } catch (Exception e) { app.log(e.toString()); }
    }
}
