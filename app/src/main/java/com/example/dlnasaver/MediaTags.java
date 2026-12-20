package com.example.dlnasaver;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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

    /** 下载封面，最多 8 MB（网易云原图常 3 MB+）；失败一律返回 null，不阻塞主流程。 */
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
                    if (total > 8 * 1024 * 1024) return null;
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

    /** 按格式写标签：mp3 → ID3v2.4；m4a/mp4 → MP4 ilst。无可用字段时不改动文件。 */
    public static boolean apply(File file, String display, Tags tags) {
        if (file == null || !file.exists() || tags == null) return false;
        String ext = display.toLowerCase(Locale.US);
        boolean mp3 = ext.endsWith(".mp3");
        boolean mp4 = ext.endsWith(".m4a") || ext.endsWith(".mp4")
                || ext.endsWith(".m4b") || ext.endsWith(".aac");
        if (!mp3 && !mp4) return false;
        String title = tags.title;
        if (title.isEmpty()) {
            int dot = display.lastIndexOf('.');
            title = dot > 0 ? display.substring(0, dot) : display;
        }
        Art art = fetchArt(tags.artUri);
        if (mp4) return applyMp4(file, title, tags, art);
        return applyId3(file, title, tags, art);
    }

    private static boolean applyId3(File file, String title, Tags tags, Art art) {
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
        return swapFiles(file, tagged);
    }

    /** 安全替换：先备份原文件，替换失败则恢复，绝不留下半截文件。 */
    private static boolean swapFiles(File file, File tagged) {
        File backup = new File(file.getParentFile(), file.getName() + ".bak");
        if (backup.exists()) backup.delete();
        if (file.renameTo(backup)) {
            if (tagged.renameTo(file)) { backup.delete(); return true; }
            backup.renameTo(file);
        }
        tagged.delete();
        return false;
    }

    // ---------------------------------------------------------------------
    // MP4 / m4a：在 moov/udta/meta/ilst 里写 iTunes 风格 atoms
    // ---------------------------------------------------------------------

    private static final Set<String> CONTAINERS = new HashSet<>(Arrays.asList(
            "trak", "mdia", "minf", "stbl", "edts", "dinf"));

    private static final class Box {
        String type;
        long off, size;
        int hdr;
    }

    private static void addItem(List<byte[]> items, String type, String value) {
        if (value == null || value.isEmpty()) return;
        byte[] head = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                .putInt(1).putInt(0).array(); // version/flags=1 (UTF-8), locale=0
        byte[] data = box("data", head, value.getBytes(StandardCharsets.UTF_8));
        items.add(box(type, data));
    }

    private static void addCover(List<byte[]> items, Art art) {
        int flag = art.mime.contains("png") ? 14 : 13; // 13=JPEG, 14=PNG
        byte[] head = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                .putInt(flag).putInt(0).array();
        byte[] data = box("data", head, art.data);
        items.add(box("covr", data));
    }

    private static boolean applyMp4(File file, String title, Tags tags, Art art) {
        List<byte[]> items = new ArrayList<>();
        addItem(items, "\u00a9nam", title);
        addItem(items, "\u00a9ART", tags.artist);
        addItem(items, "\u00a9alb", tags.album);
        addItem(items, "aART", tags.artist);
        addItem(items, "\u00a9day", tags.year);
        if (art != null) addCover(items, art);
        if (items.isEmpty()) return false;

        File tagged = new File(file.getParentFile(), file.getName() + ".tag");
        try (RandomAccessFile r = new RandomAccessFile(file, "r")) {
            long len = r.length();
            List<Box> tops = boxes(r, 0, len);
            Box moov = null;
            for (Box b : tops) if ("moov".equals(b.type)) { moov = b; break; }
            if (moov == null) return false;

            // 保留 moov 内除 udta 外的所有 box，重建 udta/meta/ilst
            List<Box> children = boxes(r, moov.off + moov.hdr, moov.off + moov.size);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            boolean hasUdta = false;
            byte[] oldMetaHdlr = null;
            for (Box c : children) {
                if ("udta".equals(c.type)) {
                    hasUdta = true;
                    List<Box> uc = boxes(r, c.off + c.hdr, c.off + c.size);
                    for (Box u : uc) {
                        if ("meta".equals(u.type)) {
                            byte[] mp = payload(r, u);
                            List<Box> mc = boxes(r, u.off + u.hdr + 4, u.off + u.size);
                            for (Box m : mc) if ("hdlr".equals(m.type)) {
                                byte[] h = new byte[(int) (m.size - m.hdr)];
                                r.seek(m.off + m.hdr); r.readFully(h);
                                oldMetaHdlr = box("hdlr", h);
                            }
                        }
                    }
                } else {
                    byte[] p = payload(r, c);
                    byte[] full = box(c.type, p);
                    body.write(full, 0, full.length);
                }
            }
            byte[] hdlr = oldMetaHdlr != null ? oldMetaHdlr
                    : box("hdlr", ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN)
                            .putInt(0).putInt(0).put((byte) 'm').put((byte) 'd').put((byte) 'i')
                            .put((byte) 'r').put((byte) 'a').put((byte) 'p').put((byte) 'l')
                            .array());
            byte[] ilst = box("ilst", items.toArray(new byte[0][]));
            byte[] meta = box("meta", new byte[4], hdlr, ilst); // meta 为 full box，前 4 字节 version/flags
            byte[] udta = box("udta", meta);
            body.write(udta, 0, udta.length);
            if (!hasUdta) { /* 已追加到末尾 */ }

            byte[] newChildren = body.toByteArray();
            int newMoovSize = 8 + newChildren.length;
            int delta = newMoovSize - (int) moov.size;
            byte[] patched = patchChildren(newChildren, delta);
            byte[] newMoov = box("moov", patched);

            try (OutputStream os = new FileOutputStream(tagged)) {
                copyRange(r, os, 0, moov.off);
                os.write(newMoov);
                copyRange(r, os, moov.off + moov.size, len);
                os.flush();
            }
            return swapFiles(file, tagged);
        } catch (Exception e) {
            tagged.delete();
            return false;
        }
    }

    /** 读取 [start,end) 内的顶层 box 布局（只读头，不读内容）。 */
    private static List<Box> boxes(RandomAccessFile r, long start, long end) throws Exception {
        List<Box> out = new ArrayList<>();
        long p = start;
        while (p + 8 <= end) {
            r.seek(p);
            long sz = Integer.toUnsignedLong(r.readInt());
            byte[] t = new byte[4];
            r.readFully(t);
            String type = new String(t, StandardCharsets.ISO_8859_1);
            int hdr = 8;
            if (sz == 1) { sz = r.readLong(); hdr = 16; }
            else if (sz == 0) sz = end - p;
            if (sz < hdr || p + sz > end) break;
            Box b = new Box();
            b.type = type; b.off = p; b.size = sz; b.hdr = hdr;
            out.add(b);
            p += sz;
        }
        return out;
    }

    private static byte[] payload(RandomAccessFile r, Box b) throws Exception {
        byte[] d = new byte[(int) (b.size - b.hdr)];
        r.seek(b.off + b.hdr);
        r.readFully(d);
        return d;
    }

    /** moov 变大后，mdat 后移 delta，stco/co64 里的绝对 chunk 偏移必须同步 += delta。 */
    private static byte[] patchChildren(byte[] children, int delta) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int p = 0;
        while (p + 8 <= children.length) {
            int sz = beInt(children, p);
            String type = new String(children, p + 4, 4, StandardCharsets.ISO_8859_1);
            if (sz < 8 || p + sz > children.length) break;
            byte[] payload = Arrays.copyOfRange(children, p + 8, p + sz);
            if ("stco".equals(type)) payload = patchOffsets(payload, 4, delta);
            else if ("co64".equals(type)) payload = patchOffsets(payload, 8, delta);
            else if (CONTAINERS.contains(type)) payload = patchChildren(payload, delta);
            byte[] full = box(type, payload);
            o.write(full, 0, full.length);
            p += sz;
        }
        return o.toByteArray();
    }

    private static byte[] patchOffsets(byte[] p, int width, int delta) {
        byte[] r = p.clone();
        if (r.length < 8) return r;
        int n = beInt(r, 4);
        int off = 8;
        for (int i = 0; i < n && off + width <= r.length; i++, off += width) {
            if (width == 4) putBeInt(r, off, beInt(r, off) + delta);
            else putBeLong(r, off, beLong(r, off) + delta);
        }
        return r;
    }

    private static int beInt(byte[] b, int o) {
        return ((b[o] & 0xff) << 24) | ((b[o + 1] & 0xff) << 16)
                | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff);
    }

    private static void putBeInt(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24); b[o + 1] = (byte) (v >>> 16);
        b[o + 2] = (byte) (v >>> 8); b[o + 3] = (byte) v;
    }

    private static long beLong(byte[] b, int o) {
        return ((long) beInt(b, o) << 32) | (beInt(b, o + 4) & 0xffffffffL);
    }

    private static void putBeLong(byte[] b, int o, long v) {
        putBeInt(b, o, (int) (v >>> 32));
        putBeInt(b, o + 4, (int) v);
    }

    private static byte[] box(String type, byte[]... parts) {
        int n = 8;
        for (byte[] p : parts) n += p.length;
        ByteBuffer b = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN);
        b.putInt(n);
        b.put(type.getBytes(StandardCharsets.ISO_8859_1));
        for (byte[] p : parts) b.put(p);
        return b.array();
    }

    private static void copyRange(RandomAccessFile r, OutputStream os, long from, long to)
            throws Exception {
        r.seek(from);
        byte[] b = new byte[64 * 1024];
        long left = to - from;
        while (left > 0) {
            int n = (int) Math.min(b.length, left);
            r.readFully(b, 0, n);
            os.write(b, 0, n);
            left -= n;
        }
    }
}
