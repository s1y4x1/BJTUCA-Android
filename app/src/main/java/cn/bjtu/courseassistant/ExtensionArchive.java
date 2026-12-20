package cn.bjtu.courseassistant;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Extracts only Android-supported extension files, never archive-provided Android host code. */
final class ExtensionArchive {
    interface Progress { void update(long completed, long total); }
    static final long MAX_EXPANDED = 512L * 1024 * 1024;
    static void extract(File archive, File destination, Progress progress) throws IOException {
        if (destination.exists()) throw new IOException("安装临时目录已存在");
        Files.createDirectories(destination.toPath());
        try (ZipFile zip = new ZipFile(archive)) {
            List<? extends ZipEntry> entries = Collections.list(zip.entries());
            if (entries.size() > 30000) throw new IOException("压缩包文件数过多");
            String prefix = null;
            for (ZipEntry entry : entries) {
                String name = entry.getName();
                validatePath(name);
                if (name.equals("manifest.json") || name.matches("[^/]+/manifest\\.json")) {
                    if (prefix != null) throw new IOException("压缩包包含多个扩展根目录");
                    prefix = name.substring(0, name.length() - "manifest.json".length());
                }
            }
            if (prefix == null) throw new IOException("压缩包中没有扩展 manifest.json");
            List<ZipEntry> selected = new ArrayList<>(); Set<String> names = new HashSet<>(); long total = 0;
            for (ZipEntry entry : entries) {
                if (entry.isDirectory() || !entry.getName().startsWith(prefix)) continue;
                String relative = entry.getName().substring(prefix.length());
                if (!ExtensionAdapter.accepts(relative)) continue;
                if (!names.add(relative.toLowerCase(Locale.ROOT))) throw new IOException("压缩包包含重名路径：" + relative);
                if (entry.getSize() < 0 || entry.getSize() > MAX_EXPANDED - total) throw new IOException("解压大小超过安全限制");
                total += entry.getSize(); selected.add(entry);
            }
            long completed = 0; byte[] buffer = new byte[65536];
            for (ZipEntry entry : selected) {
                String relative = entry.getName().substring(prefix.length());
                File target = new File(destination, relative);
                if (!target.getCanonicalPath().startsWith(destination.getCanonicalPath() + File.separator)) throw new IOException("压缩包路径越界");
                Files.createDirectories(target.toPath().getParent());
                long written = 0; CRC32 crc = new CRC32();
                try (InputStream in = zip.getInputStream(entry); OutputStream out = new FileOutputStream(target)) {
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消安装");
                        written += count;
                        if (written > entry.getSize() || completed + count > MAX_EXPANDED) throw new IOException("压缩包大小不一致");
                        out.write(buffer, 0, count); crc.update(buffer, 0, count); completed += count;
                        progress.update(completed, total);
                    }
                }
                if (written != entry.getSize() || crc.getValue() != entry.getCrc()) throw new IOException("压缩包文件校验失败：" + relative);
            }
            progress.update(total, total);
        }
    }
    static void validatePath(String path) throws IOException {
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.contains(":")) throw new IOException("压缩包路径无效");
        for (String segment : path.split("/")) if (segment.equals("..") || segment.equals(".")) throw new IOException("压缩包路径越界");
    }
    static void removeTree(File allowedRoot, File target) throws IOException {
        Path root = allowedRoot.getCanonicalFile().toPath(), path = target.getCanonicalFile().toPath();
        if (root.equals(path) || !path.startsWith(root)) throw new IOException("拒绝删除安装区以外的目录");
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException { Files.delete(file); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException { if (error != null) throw error; Files.delete(dir); return FileVisitResult.CONTINUE; }
        });
    }
}
