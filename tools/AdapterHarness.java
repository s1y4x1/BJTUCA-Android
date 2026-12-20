package cn.bjtu.courseassistant;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Desktop harness executes the same Java adapter/extractor shipped in the APK. */
public final class AdapterHarness {
    interface Check { void run() throws Exception; }
    static void fails(Check check) throws Exception {
        try { check.run(); } catch (IOException expected) { return; }
        throw new AssertionError("Expected IOException");
    }
    static File zip(File root, String file, String... pairs) throws Exception {
        File path = new File(root, file);
        try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(path))) {
            for (int i = 0; i < pairs.length; i += 2) {
                out.putNextEntry(new ZipEntry(pairs[i])); out.write(pairs[i + 1].getBytes(StandardCharsets.UTF_8)); out.closeEntry();
            }
        }
        return path;
    }
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        if (args.length > 2) {
            ExtensionArchive.extract(new File(args[2]), root, (done, total) -> {});
            File runtime = new File(args[3]);
            File target = new File(root, "android"); target.mkdirs();
            for (File source : runtime.listFiles()) Files.copy(source.toPath(), new File(target, source.getName()).toPath());
        }
        List<String[]> patches = new ArrayList<>();
        for (String line : Files.readAllLines(new File(args[1]).toPath(), StandardCharsets.UTF_8)) {
            String[] cells = line.split("\t", -1);
            for (int i = 0; i < cells.length; i++) cells[i] = new String(Base64.getDecoder().decode(cells[i]), StandardCharsets.UTF_8);
            patches.add(cells);
        }
        ExtensionAdapter.adapt(root, patches);
        File tests = new File(root.getParentFile(), "archive-tests"); tests.mkdirs();
        File normal = zip(tests, "normal.zip", "repo/manifest.json", "{}", "repo/app/app.html", "ok", "repo/android/runtime.js", "evil", "repo/downloads/file.txt", "keep out", "repo/modules/qwen/test.js", "disabled");
        File target = new File(tests, "normal"); final long[] last = {0,0};
        ExtensionArchive.extract(normal, target, (done, total) -> { if (done < last[0] || done > total) throw new AssertionError(); last[0] = done; last[1] = total; });
        if (!new File(target, "app/app.html").isFile() || new File(target, "android").exists() || new File(target, "downloads").exists() || new File(target, "modules/qwen").exists() || last[0] != last[1]) throw new AssertionError("Archive filtering/progress failed");
        fails(() -> ExtensionArchive.extract(normal, target, (d,t)->{}));
        fails(() -> ExtensionArchive.extract(zip(tests, "traversal.zip", "repo/manifest.json", "{}", "repo/../evil.js", "x"), new File(tests,"traversal"), (d,t)->{}));
        fails(() -> ExtensionArchive.extract(zip(tests, "absolute.zip", "/tmp/x", "x"), new File(tests,"absolute"), (d,t)->{}));
        fails(() -> ExtensionArchive.extract(zip(tests, "backslash.zip", "repo\\evil.js", "x"), new File(tests,"backslash"), (d,t)->{}));
        fails(() -> ExtensionArchive.extract(zip(tests, "multiple.zip", "a/manifest.json", "{}", "b/manifest.json", "{}"), new File(tests,"multiple"), (d,t)->{}));
        fails(() -> ExtensionArchive.extract(zip(tests, "missing.zip", "repo/app/app.html", "x"), new File(tests,"missing"), (d,t)->{}));
        fails(() -> ExtensionArchive.removeTree(tests, tests));
        fails(() -> ExtensionArchive.removeTree(tests, root));
        ExtensionArchive.removeTree(tests, target);
        if (target.exists()) throw new AssertionError("Cleanup failed");
        if (ExtensionAdapter.accepts("modules/ve/node_modules/a.js") || ExtensionAdapter.accepts("android/runtime.js")) throw new AssertionError();
        fails(() -> ExtensionAdapter.patch(root, "app/app.js", "missing-adapter-anchor", "x"));
        System.out.println("Native adapter and archive safety checks passed");
    }
}
