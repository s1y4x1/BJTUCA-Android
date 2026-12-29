package cn.bjtu.courseassistant;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Pure filesystem adaptation: runs on Android and in the desktop verification harness. */
final class ExtensionAdapter {
    static final String[] MODULES = {"ve", "sso", "academic", "mail", "captcha", "chatroom", "ecard"};
    static final Set<String> ROOTS = new HashSet<>(Arrays.asList("_locales", "app", "background", "cache", "core", "icons", "options", "popup", "QR", "UI"));
    static final Set<String> EXCLUDED = new HashSet<>(Arrays.asList("node_modules", "build", ".git", ".gradle", ".idea", "external"));
    static final Set<String> EXCLUDED_FILES = new HashSet<>(Arrays.asList("bridge.json", "package-lock.json", "account-upload.js", "android-webview-loader.js", "omnibox.js"));
    static boolean accepts(String name) {
        String[] parts = name.split("/", -1);
        if (parts.length == 0 || !(ROOTS.contains(parts[0]) || name.equals("manifest.json")
            || parts[0].equals("modules") && parts.length > 2 && Arrays.asList(MODULES).contains(parts[1]))) return false;
        for (String part : parts) if (EXCLUDED.contains(part) || part.equals("..") || part.equals(".") || part.isEmpty()) return false;
        String base = parts[parts.length - 1];
        return !EXCLUDED_FILES.contains(base) && base.matches("(?i).+\\.(?:html?|js|mjs|css|json|svg|png|jpe?g|gif|ico|webp|webm|mp[34]|woff2?|ttf|wasm|onnx|gz)");
    }
    static String read(File root, String name) throws IOException {
        return new String(Files.readAllBytes(new File(root, name).toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
    static void write(File root, String name, String value) throws IOException {
        File file = new File(root, name); Files.createDirectories(file.toPath().getParent());
        Files.write(file.toPath(), value.getBytes(StandardCharsets.UTF_8));
    }
    static void patch(File root, String name, String before, String after) throws IOException {
        String code = read(root, name);
        int index = code.indexOf(before);
        if (index < 0 && name.equals("modules/chatroom/background-mode.js") && code.contains(after)) return;
        if (index < 0) throw new IOException("此扩展版本需要更新 Android 适配层：" + name);
        write(root, name, code.substring(0, index) + after + code.substring(index + before.length()));
    }
    static void copyComponents(File source, File target) throws IOException {
        for (String name : Arrays.asList("UI/vendor/katex", "UI/vendor/highlight",
                "modules/captcha/vendor/tesseract-core-simd.wasm.js")) {
            File entry = new File(source, name);
            if (entry.exists()) copyLocal(entry, new File(target, name));
        }
    }
    static void copyLocal(File source, File target) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if (Files.isSymbolicLink(source.toPath()) || source.getName().endsWith(".part")) return;
        if (source.isDirectory()) {
            File[] children = source.listFiles();
            if (children == null) throw new IOException("无法读取 " + source);
            for (File child : children) {
                if (!child.getName().equals("android")) copyLocal(child, new File(target, child.getName()));
            }
        } else if (source.isFile() && !target.exists()) {
            Files.createDirectories(target.getParentFile().toPath());
            Files.copy(source.toPath(), target.toPath());
        }
    }
    static void adapt(File root, List<String[]> patches) throws IOException {
        adapt(root, patches, false);
    }
    static void adapt(File root, List<String[]> patches, boolean refresh) throws IOException {
        for (String module : MODULES) if (!new File(root, "modules/" + module + "/module.json").isFile())
            throw new IOException("扩展包缺少必需模块：" + module);
        File android = new File(root, "android");
        if (!new File(android, "runtime.js").isFile()) throw new IOException("缺少 Android 运行层");
        String source = read(root, "background/background.js").replaceAll("const OPTIONAL_CONTENT_SCRIPTS = \\[[\\s\\S]*?\\n\\];", "const OPTIONAL_CONTENT_SCRIPTS = [];");
        Matcher imports = Pattern.compile("^(?:(const (\\w+) = )|(if \\((\\w+)\\) ))?(tryImportModuleScripts|importScripts)\\(([\\s\\S]*?)\\);", Pattern.MULTILINE).matcher(source);
        List<String> scripts = new ArrayList<>(); scripts.add("<script src=\"runtime.js\"></script>"); scripts.add("<script src=\"../core/offscreen-manager.js\"></script>");
        Map<String, Boolean> flags = new HashMap<>(); int cursor = 0, part = 0;
        while (imports.find()) {
            part = segment(root, scripts, source.substring(cursor, imports.start()), part);
            Matcher paths = Pattern.compile("['\"]([^'\"]+)['\"]").matcher(imports.group(6));
            List<String> files = new ArrayList<>(); boolean ready = imports.group(4) == null || Boolean.TRUE.equals(flags.get(imports.group(4)));
            while (paths.find()) {
                String file = Paths.get("background", paths.group(1)).normalize().toString().replace('\\', '/');
                if (file.startsWith("../") || !new File(root, file).isFile()) ready = false;
                files.add(file);
            }
            if (ready) for (String file : files) scripts.add("<script src=\"../" + file + "\"></script>");
            if (imports.group(2) != null) {
                flags.put(imports.group(2), ready);
                part = segment(root, scripts, "const " + imports.group(2) + " = " + ready + ";", part);
            }
            cursor = imports.end();
        }
        segment(root, scripts, source.substring(cursor), part);
        scripts.add("<script src=\"background-start.js\"></script>");
        write(root, "android/background.html", "<!doctype html><html><head><meta charset=\"utf-8\"></head><body>" + String.join("\n", scripts) + "</body></html>");
        if (refresh) {
            // HTML injection, pointer events and module filtering are already installed.
            for (String[] entry : patches) {
                String code = read(root, entry[0]);
                if (!entry[2].isEmpty() && code.contains(entry[2])) continue;
                if (code.contains(entry[1])) patch(root, entry[0], entry[1], entry[2]);
            }
            return;
        }
        adaptHtml(root, root);
        for (String[] entry : patches) patch(root, entry[0], entry[1], entry[2]);
        String app = read(root, "app/app.js"); int start = app.indexOf("function setupRightColumnResizer()");
        int end = app.indexOf("\nfunction ", start + 1);
        if (start < 0 || end < 0) throw new IOException("扩展分栏实现已变化，需要更新 Android 适配层");
        String split = app.substring(start, end).replace("'mousedown'", "'pointerdown'").replace("'mousemove'", "'pointermove'").replace("'mouseup'", "'pointerup'")
            .replace("window.addEventListener('pointerup', onUp);", "window.addEventListener('pointerup', onUp);\n    window.addEventListener('pointercancel', onUp);")
            .replace("window.removeEventListener('pointerup', onUp);", "window.removeEventListener('pointerup', onUp);\n    window.removeEventListener('pointercancel', onUp);");
        write(root, "app/app.js", app.substring(0, start) + split + app.substring(end));
        String selected = "[\"" + String.join("\",\"", MODULES) + "\"]";
        write(root, "core/module-registry.js", read(root, "core/module-registry.js")
            .replace("typeof document !== 'undefined'", "typeof document !== 'undefined' && !globalThis.BJTU_ANDROID_BACKGROUND")
            .replace("if (!MODULES[id]) return false;", "if (!MODULES[id] || !" + selected + ".includes(id)) return false;"));
        for (String required : Arrays.asList("app/app.html", "android/background.html", "UI/theme.js"))
            if (!new File(root, required).isFile()) throw new IOException("扩展包缺少：" + required);
    }
    private static int segment(File root, List<String> scripts, String text, int part) throws IOException {
        if (text.trim().isEmpty()) return part;
        String name = "background-" + part + ".js";
        write(root, "android/" + name, text.replace("if (details.reason === 'install')", "if (false && details.reason === 'install')"));
        scripts.add("<script src=\"" + name + "\"></script>"); return part + 1;
    }
    private static void adaptHtml(File root, File dir) throws IOException {
        File[] entries = dir.listFiles(); if (entries == null) throw new IOException("无法读取 " + dir);
        for (File file : entries) {
            if (file.isDirectory()) { adaptHtml(root, file); continue; }
            String relative = root.toPath().relativize(file.toPath()).toString().replace('\\', '/');
            if (!relative.matches("(?i).*\\.html?") || relative.equals("android/background.html")) continue;
            String base = file.getParentFile().toPath().relativize(new File(root, "android").toPath()).toString().replace('\\', '/');
            String html = read(root, relative).replaceAll("(?i)<script\\b[^>]*\\bsrc=[\"'][^\"']*(?:(?:android-webview-loader|api-loader|qwen-app-loader|updater-loader|toolbar-pin)\\.js|(?:[^\"']*/)?updater/[^\"']*\\.js)[\"'][^>]*>\\s*</script>", "");
            Matcher head = Pattern.compile("<head\\b[^>]*>", Pattern.CASE_INSENSITIVE).matcher(html);
            if (head.find()) html = head.replaceFirst(Matcher.quoteReplacement(head.group() + "\n<script src=\"" + base + "/runtime.js\"></script>\n<link rel=\"stylesheet\" href=\"" + base + "/mobile.css\">\n<script defer src=\"" + base + "/mobile.js\"></script>"));
            write(root, relative, html);
        }
    }
}
