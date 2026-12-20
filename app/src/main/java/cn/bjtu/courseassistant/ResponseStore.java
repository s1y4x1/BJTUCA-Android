package cn.bjtu.courseassistant;

import java.io.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Disk-backed network replies; no whole-response Base64/JSON allocation on the Java heap. */
final class ResponseStore {
    static final int CHUNK_SIZE = 65536;
    final File directory;
    final Map<String, Entry> entries = new LinkedHashMap<>();
    volatile boolean closed;
    static final class Entry {
        final int owner; final File file; final long created = System.currentTimeMillis();
        Entry(int owner, File file) { this.owner = owner; this.file = file; }
    }
    static final class Chunk {
        final byte[] bytes; final boolean done;
        Chunk(byte[] bytes, boolean done) { this.bytes = bytes; this.done = done; }
    }
    ResponseStore(File directory) { this.directory = directory; }
    String store(int owner, InputStream input, long limit, BooleanSupplier cancelled) throws IOException {
        if (closed) throw new IOException("页面已关闭");
        File file = File.createTempFile("response-", ".body", directory);
        boolean retained = false;
        try {
            try (OutputStream output = new FileOutputStream(file)) {
                byte[] buffer = new byte[CHUNK_SIZE]; int count; long size = 0;
                while (input != null && (count = input.read(buffer)) != -1) {
                    if (cancelled.getAsBoolean()) throw new IOException("请求已取消");
                    size += count;
                    if (size > limit) throw new IOException("接口响应过大，请使用下载按钮保存文件");
                    output.write(buffer, 0, count);
                }
            }
            synchronized (this) {
                if (closed || cancelled.getAsBoolean()) throw new IOException("请求已取消");
                long now = System.currentTimeMillis(), total = file.length();
                Iterator<Entry> iterator = entries.values().iterator();
                while (iterator.hasNext()) {
                    Entry entry = iterator.next();
                    if (now - entry.created > 600000) { entry.file.delete(); iterator.remove(); }
                    else total += entry.file.length();
                }
                if (entries.size() >= 32 || total > 256L * 1024 * 1024) throw new IOException("未读取的响应过多，请关闭多余页面后重试");
                String id = UUID.randomUUID().toString(); entries.put(id, new Entry(owner, file));
                retained = true; return id;
            }
        } finally { if (!retained) file.delete(); }
    }
    synchronized Chunk read(int owner, String id, long offset) throws IOException {
        Entry entry = entries.get(id);
        if (entry == null || entry.owner != owner) throw new IOException("响应不存在或归属不匹配");
        if (offset < 0 || offset > entry.file.length()) throw new IOException("响应读取位置无效");
        try (RandomAccessFile input = new RandomAccessFile(entry.file, "r")) {
            input.seek(offset);
            byte[] bytes = new byte[(int) Math.min(CHUNK_SIZE, input.length() - offset)];
            input.readFully(bytes);
            boolean done = offset + bytes.length == input.length();
            if (done) { input.close(); close(owner, id); }
            return new Chunk(bytes, done);
        }
    }
    synchronized void close(int owner, String id) {
        Entry entry = entries.get(id);
        if (entry != null && entry.owner == owner) { entries.remove(id); entry.file.delete(); }
    }
    synchronized void closeOwner(int owner) {
        for (String id : new ArrayList<>(entries.keySet())) close(owner, id);
    }
    synchronized void closeAll() { closed = true; for (Entry entry : entries.values()) entry.file.delete(); entries.clear(); }
}
