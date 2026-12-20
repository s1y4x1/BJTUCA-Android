package cn.bjtu.courseassistant;

import android.content.*;
import android.net.Uri;
import android.util.Base64;
import java.io.*;
import java.nio.charset.StandardCharsets;
import org.json.*;
import static cn.bjtu.courseassistant.MainActivity.*;

/** Only reads content explicitly present on the system clipboard. */
final class ClipboardAccess {
    static JSONArray read(Context context, ClipData clip) throws Exception {
        JSONArray entries = new JSONArray(); long total = 0;
        if (clip == null) return entries;
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i); JSONArray types = new JSONArray(); JSONObject data = new JSONObject();
            Uri uri = item.getUri();
            if (uri != null && "content".equals(uri.getScheme())) {
                String type = context.getContentResolver().getType(uri);
                if (type == null) type = "application/octet-stream";
                try (InputStream input = context.getContentResolver().openInputStream(uri); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    if (input == null) throw new IOException("无法打开剪贴板文件，请使用选择文件按钮");
                    byte[] buffer = new byte[65536]; int count;
                    while ((count = input.read(buffer)) != -1) {
                        total += count;
                        if (total > 8L * 1024 * 1024) throw new IOException("剪贴板文件超过 8 MiB，请使用选择文件按钮上传");
                        output.write(buffer, 0, count);
                    }
                    types.put(type); data.put(type, Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));
                }
            } else {
                if (item.getText() != null) {
                    byte[] text = item.getText().toString().getBytes(StandardCharsets.UTF_8); total += text.length;
                    if (total > 8L * 1024 * 1024) throw new IOException("剪贴板内容过大，请使用文件上传");
                    types.put("text/plain"); data.put("text/plain", Base64.encodeToString(text, Base64.NO_WRAP));
                }
                if (item.getHtmlText() != null) {
                    byte[] html = item.getHtmlText().getBytes(StandardCharsets.UTF_8); total += html.length;
                    if (total > 8L * 1024 * 1024) throw new IOException("剪贴板内容过大，请使用文件上传");
                    types.put("text/html"); data.put("text/html", Base64.encodeToString(html, Base64.NO_WRAP));
                }
            }
            if (types.length() > 0) entries.put(obj("types", types, "data", data));
        }
        return entries;
    }
}
