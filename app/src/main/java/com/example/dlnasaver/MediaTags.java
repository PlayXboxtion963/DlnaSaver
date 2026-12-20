package com.example.dlnasaver;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 从 DIDL-Lite 解析曲目信息，并把 ID3v2.4 标签（含封面）写进 mp3。
 * 纯 Java + Android Framework，无第三方依赖；写标签失败不影响下载本身。
 */
public final class MediaTags {

    public static final class Tags {
        public String title = "", artist = "", album = "", artUri = "", year = "", track = "";

        public boolean hasAny() {
            return !(title.isEmpty() && artist.isEmpty() && album.isEmpty()
                    && year.isEmpty() && track.isEmpty() && artUri.isEmpty());
        }
    }

    private static final class Art {
        final byte[] data;
        final String mime;
        Art(byte[] data, String mime) { this.data = data; this.mime = mime; }
    }

    private MediaTags() {}

    /** 取 DIDL-Lite 里第一个非空标签值，兼容多层 SOAP 转义与命名空间前缀。 */
    private static String first(String plain, String... names) {
        for (String n : names) {
            String v = Util.extractTagDeep(plain, n);
            if (v.isEmpty()) continue;
            v = v.replaceAll("<[^>]*>", "").trim();
            if (!v.isEmpty() && !"unknown".equalsIgnoreCase(v)) return v;
        }
        return "";
    }

    public static Tags parse(String meta) {
        Tags t = new Tags();
        if (meta == null || meta.isEmpty()) return t;
        String plain = Util.unescapeDeep(meta);
        t.title = first(plain, "dc:title", "title", "upnp:title", "media:title");
        t.artist = first(plain, "upnp:artist", "dc:creator", "upnp:author", "artist", "creator");
        t.album = first(plain, "upnp:album", "album", "dc:relation");
        t.artUri = first(plain, "upnp:albumArtURI", "upnp:albumArtUrl", "albumArtURI", "dc:thumbnail");
        t.year = first(plain, "dc:date", "upnp:year", "date");
        t.track = first(plain, "upnp:originalTrackNumber", "trackNumber");
        if (t.year.length() > 4) t.year = t.year.substring(0, 4);
        if (!t.artUri.startsWith("http://") && !t.artUri.startsWith("https://")) t.artUri = "";
        return t;
    }

    /** 下载封面，最多 2 MB；失败一律返回 null，不阻塞主流程。 */
    private static Art fetchArt(String uri) {
        if (uri == null || uri.isEmpty()) return null;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(uri).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "DLNA/1.50 DLNASaver/1.0");
            c.setRequestProperty("Accept", "image/*,*/*");
            if (c.getResponseCode() >= 400) return null;
            String mime = mimeOf(c.getContentType(), null);
            try (InputStream in = c.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] b = new byte[8192];
                int n, total = 0;
                while ((n = in.read(b)) != -1) {
                    total += n;
                    if (total > 2 * 1024 * 1024) return null;
                    bos.write(b, 0, n);
                }
                byte[] data = bos.toByteArray();
                if (data.length < 100) return null;
                return new Art(data, mimeOf(c.getContentType(), data));
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String mimeOf(String header, byte[] data) {
        if (header != null) {
            String h = header.split(";")[0].trim().toLowerCase();
            if (h.startsWith("image/")) return h;
        }
        if (data != null && data.length > 3) {
            if ((data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xd8) return "image/jpeg";
            if ((data[0] & 0xff) == 0x89 && data[1] == 'P') return "image/png";
        }
        return "image/jpeg";
    }

    /** 给 mp3 写入 ID3v2.4 标签；非 mp3 或无可用字段时不改动文件。 */
    public static boolean apply(File file, String display, Tags tags) {
        if (file == null || !file.exists() || tags == null) return false;
        if (!display.toLowerCase(java.util.Locale.US).endsWith(".mp3")) return false;
        String title = tags.title;
        if (title.isEmpty()) {
            int dot = display.lastIndexOf('.');
            title = dot > 0 ? display.substring(0, dot) : display;
        }
        Art art = fetchArt(tags.artUri);

        List<byte[]> frames = new ArrayList<>();
        addText(frames, "TIT2", title);
        addText(frames, "TPE1", tags.artist);
        addText(frames, "TALB", tags.album);
        addText(frames, "TDRC", tags.year);
        addText(frames, "TRCK", tags.track);
        if (art != null) addApic(frames, art);
        if (frames.isEmpty()) return false;

        int size = 0;
        for (byte[] f : frames) size += f.length;
        ByteArrayOutputStream tag = new ByteArrayOutputStream();
        tag.write('I'); tag.write('D'); tag.write('3');
        tag.write(4); tag.write(0); tag.write(0); // v2.4, no flags
        syncSafe(tag, size);
        for (byte[] f : frames) tag.write(f, 0, f.length);
        return replaceWithTag(file, tag.toByteArray());
    }

    private static void addText(List<byte[]> frames, String id, String value) {
        if (value == null || value.isEmpty()) return;
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        d.write(0x03); // UTF-8
        byte[] b = value.getBytes(StandardCharsets.UTF_8);
        d.write(b, 0, b.length);
        frames.add(frame(id, d.toByteArray()));
    }

    private static void addApic(List<byte[]> frames, Art art) {
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        d.write(0x03); // UTF-8 text encoding
        byte[] mime = art.mime.getBytes(StandardCharsets.ISO_8859_1);
        d.write(mime, 0, mime.length);
        d.write(0);
        d.write(0x03); // picture type: front cover
        d.write(0);    // empty description
        d.write(art.data, 0, art.data.length);
        frames.add(frame("APIC", d.toByteArray()));
    }

    private static byte[] frame(String id, byte[] data) {
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        byte[] b = id.getBytes(StandardCharsets.ISO_8859_1);
        f.write(b, 0, 4);
        syncSafe(f, data.length);
        f.write(0); f.write(0); // frame flags
        f.write(data, 0, data.length);
        return f.toByteArray();
    }

    /** ID3v2 用 synchsafe integer：每个字节只用低 7 位。 */
    private static void syncSafe(ByteArrayOutputStream o, int v) {
        o.write((v >>> 21) & 0x7f);
        o.write((v >>> 14) & 0x7f);
        o.write((v >>> 7) & 0x7f);
        o.write(v & 0x7f);
    }

    /** 文件已有 ID3v2 标签时返回其总长度，便于覆盖而不是叠加。 */
    private static long existingTagLen(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] h = new byte[10];
            if (in.read(h) != 10) return 0;
            if (h[0] != 'I' || h[1] != 'D' || h[2] != '3') return 0;
            int size = ((h[6] & 0x7f) << 21) | ((h[7] & 0x7f) << 14)
                    | ((h[8] & 0x7f) << 7) | (h[9] & 0x7f);
            long len = 10L + size;
            if ((h[5] & 0x10) != 0) len += 10; // footer present
            return len;
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean replaceWithTag(File file, byte[] tag) {
        File tagged = new File(file.getParentFile(), file.getName() + ".tag");
        File backup = new File(file.getParentFile(), file.getName() + ".bak");
        try (OutputStream os = new FileOutputStream(tagged);
             InputStream is = new FileInputStream(file)) {
            os.write(tag);
            long skip = existingTagLen(file);
            if (skip > 0) is.skip(skip);
            byte[] b = new byte[16 * 1024];
            int n;
            while ((n = is.read(b)) != -1) os.write(b, 0, n);
            os.flush();
        } catch (Exception e) {
            tagged.delete();
            return false;
        }
        if (backup.exists()) backup.delete();
        if (file.renameTo(backup)) {
            if (tagged.renameTo(file)) { backup.delete(); return true; }
            backup.renameTo(file); // 恢复原文件
        }
        tagged.delete();
        return false;
    }
}
