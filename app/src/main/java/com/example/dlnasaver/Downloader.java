package com.example.dlnasaver;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把投屏推过来的 URL 下载到 Download/DLNA-Downloads。
 * 支持断点续传、DIDL 标题命名、HTTP 直链与 HLS(m3u8) 分片合并为 .ts。
 */
public class Downloader {

    private static final String UA = "DLNA/1.50 DLNASaver/1.0 (UPnP/1.0; MediaRenderer)";
    private static final String SUBDIR = "DLNA-Downloads";

    private final Context ctx;
    private final ReceiverState state;
    /** 4 个并发下载；超出的任务排队，但仍会在界面列表里显示为「排队中」。 */
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Set<String> inFlight = Collections.synchronizedSet(new HashSet<String>());
    /** 已处理过的 URL，避免 Play 等后续动作触发重复下载。 */
    private final Set<String> handled = Collections.synchronizedSet(new HashSet<String>());
    /** 每个下载任务的唯一 id，随 start/progress/done/error 一起上报，界面才能分行显示。 */
    private final AtomicLong taskSeq = new AtomicLong();
    /** 任务 id → 正在执行的 Future，取消时据此中断线程。 */
    private final ConcurrentHashMap<Long, Future<?>> running = new ConcurrentHashMap<>();
    /** 被用户取消的任务 id 集合；stream 每读一块检查一次，命中即中止并删除临时文件。 */
    private final Set<Long> cancelled = Collections.synchronizedSet(new HashSet<Long>());

    public Downloader(Context ctx, ReceiverState state) {
        this.ctx = ctx.getApplicationContext();
        this.state = state;
    }

    public void enqueue(String url, String title, String meta) {
        if (url == null || url.isEmpty()) return;
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            state.log("不支持的媒体协议: " + url);
            return;
        }
        synchronized (inFlight) {
            if (inFlight.contains(url) || handled.contains(url)) {
                state.log("该地址已处理过，忽略重复推送");
                return;
            }
            inFlight.add(url);
            handled.add(url);
        }
        final MediaTags.Tags tags = MediaTags.parse(meta);
        final long id = taskSeq.incrementAndGet();
        // 入队即上报，让排队中的任务也出现在列表，不用等线程空出来才开始显示
        String hint = title;
        if (hint == null || hint.isEmpty()) {
            String p = url;
            int q = p.indexOf('?');
            if (q > 0) p = p.substring(0, q);
            hint = p.substring(p.lastIndexOf('/') + 1);
        }
        emit(id, "queued", hint, 0, 0, "", 0);
        Future<?> f = pool.submit(() -> {
            String display = title;
            try {
                display = download(id, url, title, tags);
            } catch (Exception e) {
                if (cancelled.contains(id)) {
                    // 取消则删除残留的 .part，避免占用空间；下次重新推送从头下载
                    try {
                        File parts = new File(ctx.getExternalFilesDir(null), "parts");
                        File tmp = new File(parts, Integer.toHexString(url.hashCode()) + ".part");
                        if (tmp.exists()) tmp.delete();
                    } catch (Exception ignored) {}
                    state.log("已取消下载: " + (display == null ? "媒体" : display));
                    emit(id, "cancelled", display == null ? "媒体" : display, 0, 0, "", 0);
                } else {
                    state.log("下载失败: " + e);
                    emit(id, "error", display == null ? "媒体" : display, 0, 0, "", 0);
                }
                synchronized (inFlight) { handled.remove(url); } // 允许下次推送重试
            } finally {
                inFlight.remove(url);
                running.remove(id);
                cancelled.remove(id);
            }
        });
        running.put(id, f);
    }

    /** 取消指定任务：中断下载线程，循环里检查 cancelled 标志后停止并清理临时文件。 */
    public void cancel(long id) {
        if (cancelled.add(id)) {
            Future<?> f = running.get(id);
            if (f != null) f.cancel(true);
        }
    }

    public void shutdown() { pool.shutdownNow(); }

    private String download(long id, String url, String title, MediaTags.Tags tags) throws Exception {
        boolean hls = isHls(url);
        File partsDir = new File(ctx.getExternalFilesDir(null), "parts");
        if (!partsDir.exists()) partsDir.mkdirs();
        File tmp = new File(partsDir, Integer.toHexString(url.hashCode()) + ".part");

        String display;
        if (hls) {
            display = makeName(title, url, null, true);
            downloadHls(id, url, tmp, display);
        } else {
            long resume = tmp.exists() ? tmp.length() : 0;
            HttpURLConnection conn = open(url, resume);
            int code = conn.getResponseCode();
            boolean append = resume > 0 && code == 206;
            if (!append) resume = 0;
            // DIDL 里没有标题时，退而从响应头的 Content-Disposition 取歌名
            if (title == null || Util.sanitizeFileName(title).isEmpty()) {
                title = Util.contentDispositionName(conn.getHeaderField("Content-Disposition"));
            }
            display = makeName(title, url, conn.getContentType(), false);
            long len = conn.getContentLengthLong();
            long total = resume + (len > 0 ? len : 0);
            state.log("开始下载: " + display + (append ? " (断点续传 " + Util.humanSize(resume) + ")" : ""));
            emit(id, "start", display, 0, 0, "", 0);
            stream(id, conn.getInputStream(), new FileOutputStream(tmp, append), display, resume, total);
            conn.disconnect();
        }
        // 把投屏 DIDL 里的标题/歌手/专辑/封面写成 ID3v2 标签，失败不影响文件本身
        try { MediaTags.apply(tmp, display, tags); } catch (Exception ignored) {}
        Published pub = publish(tmp, display);
        long size = tmp.length();
        if (!tmp.delete()) tmp.deleteOnExit();
        state.log("已保存: " + pub.name + " (" + Util.humanSize(size) + ") → Download/" + SUBDIR);
        // 用真实落盘名（重名时系统会自动加 (1)/(2) 后缀），界面才能正确关联到这个文件
        emit(id, "done", pub.name, 100, size, pub.uri == null ? "" : pub.uri.toString(), 0);
        return pub.name;
    }

    private void stream(long id, InputStream in, OutputStream out, String display, long start, long total)
            throws Exception {
        long written = start;
        try (InputStream i = in; OutputStream o = out) {
            byte[] buf = new byte[16 * 1024];
            long lastEmit = 0;
            int lastPct = -1;
            // 速度滑动窗口：累计一段时间内的字节数 / 时间差，避免单块抖动
            long speedBytes = 0;
            long speedTime = System.currentTimeMillis();
            long speed = 0;
            int n;
            while ((n = i.read(buf)) != -1) {
                if (cancelled.contains(id)) throw new InterruptedException("cancelled");
                o.write(buf, 0, n);
                written += n;
                speedBytes += n;
                // 过程中封顶 99%，100% 只在 download() 确认发布成功后发出；
                // 未知长度时按已下载字节给出平滑的近似百分比，避免进度条停在 0
                int pct = total > 0 ? (int) Math.min(99, written * 100 / total)
                        : (int) Math.min(99, written / (512 * 1024));
                long now = System.currentTimeMillis();
                long elapsed = now - speedTime;
                if (elapsed >= 500) {
                    speed = speedBytes * 1000L / elapsed;
                    speedBytes = 0;
                    speedTime = now;
                }
                if (now - lastEmit > 400 && pct != lastPct) {
                    emit(id, "progress", display, pct, written, "", speed);
                    lastEmit = now;
                    lastPct = pct;
                }
            }
            o.flush();
        }
        // Content-Length 已知却没读满（服务器断流）视为失败，不把残缺文件当成完成。
        // gzip 透明解压时 written 可能大于 total，只在明显不足时报错。
        if (total > 0 && written < total) {
            throw new Exception("下载不完整 " + Util.humanSize(written) + "/" + Util.humanSize(total));
        }
    }

    /** 极简 HLS：取媒体播放列表里的分片顺序拼接成单个 .ts 文件（TS 可直接拼接）。 */
    private void downloadHls(long id, String url, File tmp, String display) throws Exception {
        List<String> segments = new ArrayList<>();
        String playlist = fetchText(url);
        parsePlaylist(url, playlist, segments, null);
        if (segments.isEmpty()) {
            List<String> variants = new ArrayList<>();
            parsePlaylist(url, playlist, null, variants);
            if (!variants.isEmpty()) parsePlaylist(variants.get(0), fetchText(variants.get(0)), segments, null);
        }
        if (segments.isEmpty()) throw new Exception("m3u8 播放列表中没有分片");
        state.log("HLS 播放列表: " + segments.size() + " 个分片，合并为 .ts");
        emit(id, "start", display, 0, 0, "", 0);
        long hlsSpeed = 0;
        try (FileOutputStream out = new FileOutputStream(tmp, false)) {
            for (int i = 0; i < segments.size(); i++) {
                if (cancelled.contains(id)) throw new InterruptedException("cancelled");
                HttpURLConnection c = open(segments.get(i), 0);
                long before = tmp.length();
                long t0 = System.currentTimeMillis();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                }
                long elapsed = System.currentTimeMillis() - t0;
                if (elapsed > 0) hlsSpeed = (tmp.length() - before) * 1000L / elapsed;
                c.disconnect();
                int pct = (i + 1) * 100 / segments.size();
                emit(id, "progress", display, pct, tmp.length(), "", hlsSpeed);
            }
            out.flush();
        }
    }

    private static void parsePlaylist(String base, String text, List<String> segments,
                                      List<String> variants) throws Exception {
        for (String line : text.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String abs = new URL(new URL(base), s).toExternalForm();
            if (isHls(abs)) { if (variants != null) variants.add(abs); }
            else if (segments != null) segments.add(abs);
        }
    }

    private String fetchText(String url) throws Exception {
        HttpURLConnection c = open(url, 0);
        try (InputStream in = c.getInputStream(); java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) != -1) bos.write(b, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally { c.disconnect(); }
    }

    private HttpURLConnection open(String raw, long range) throws Exception {
        String url = raw.replace(" ", "%20");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "*/*");
        if (range > 0) c.setRequestProperty("Range", "bytes=" + range + "-");
        int code = c.getResponseCode();
        if (code >= 400) { c.disconnect(); throw new Exception("HTTP " + code + " → " + url); }
        return c;
    }

    /** publish 的结果：可访问的 URI 与系统最终采用的文件名（重名时可能带后缀）。 */
    private static class Published {
        final Uri uri;
        final String name;
        Published(Uri uri, String name) { this.uri = uri; this.name = name; }
    }

    private Published publish(File tmp, String display) throws Exception {
        String ext = display.contains(".") ? display.substring(display.lastIndexOf('.') + 1) : "bin";
        String mime = Util.mimeOf(ext.toLowerCase(Locale.US));
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, display);
            cv.put(MediaStore.Downloads.MIME_TYPE, mime);
            cv.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR);
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("MediaStore 插入失败");
            try (OutputStream os = ctx.getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(tmp)) {
                if (os == null) throw new Exception("无法打开输出流");
                byte[] b = new byte[16 * 1024];
                int n;
                while ((n = is.read(b)) != -1) os.write(b, 0, n);
                os.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, done, null, null);
            // MediaStore 遇到同名文件会自动改名，取回它最终采用的名字
            String realName = display;
            try (Cursor c = ctx.getContentResolver().query(uri,
                    new String[]{MediaStore.Downloads.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String s = c.getString(0);
                    if (s != null && !s.isEmpty()) realName = s;
                }
            } catch (Exception ignored) {}
            return new Published(uri, realName);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), SUBDIR);
            if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建 " + dir);
            File out = new File(dir, display);
            int i = 1;
            while (out.exists()) {
                String stem = display.contains(".") ? display.substring(0, display.lastIndexOf('.')) : display;
                String e = display.contains(".") ? display.substring(display.lastIndexOf('.')) : "";
                out = new File(dir, stem + " (" + i++ + ")" + e);
            }
            try (InputStream is = new FileInputStream(tmp); OutputStream os = new FileOutputStream(out)) {
                byte[] b = new byte[16 * 1024];
                int n;
                while ((n = is.read(b)) != -1) os.write(b, 0, n);
                os.flush();
            }
            // 触发系统媒体扫描，让音乐 App 从 ID3 读到歌手/专辑/封面
            MediaScannerConnection.scanFile(ctx, new String[]{out.getAbsolutePath()},
                    new String[]{mime}, null);
            return new Published(Uri.fromFile(out), out.getName());
        }
    }

    private String makeName(String title, String url, String contentType, boolean hls) {
        String base = Util.sanitizeFileName(title);
        String queryName = nameFromUrlQuery(url);
        // DIDL 无标题时优先用 URL 参数里的歌名，其次才是 URL 末段（常是哈希串）
        if (base.isEmpty() || (looksLikeHash(base) && !queryName.isEmpty())) {
            if (!queryName.isEmpty()) base = queryName;
        }
        if (base.isEmpty()) {
            String path = url;
            int q = path.indexOf('?');
            if (q > 0) path = path.substring(0, q);
            String last = path.substring(path.lastIndexOf('/') + 1);
            try { last = URLDecoder.decode(last, "UTF-8"); } catch (Exception ignored) {}
            base = Util.sanitizeFileName(last);
        }
        if (base.isEmpty()) base = "dlna_" + System.currentTimeMillis();
        String ext = hls ? "ts" : Util.guessExtension(url, contentType);
        // 标题本身带扩展名时不要重复追加
        int dot = base.lastIndexOf('.');
        if (dot > 0 && dot < base.length() - 1) {
            String tail = base.substring(dot + 1).toLowerCase(Locale.US);
            if (tail.matches("[a-z0-9]{1,8}")) return base.substring(0, dot + 1) + tail;
        }
        if (!base.toLowerCase(Locale.US).endsWith("." + ext)) base = base + "." + ext;
        return base;
    }

    /** URL 查询串里常见的歌名字段。 */
    private static String nameFromUrlQuery(String url) {
        int q = url.indexOf('?');
        if (q < 0) return "";
        for (String pair : url.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 1) continue;
            String k = pair.substring(0, eq).toLowerCase(Locale.US);
            if (!k.equals("filename") && !k.equals("songname") && !k.equals("song")
                    && !k.equals("title") && !k.equals("name") && !k.equals("file_name")) continue;
            String v;
            try { v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8"); }
            catch (Exception e) { v = pair.substring(eq + 1); }
            v = Util.sanitizeFileName(v);
            if (!v.isEmpty() && !looksLikeHash(v)) return v;
        }
        return "";
    }

    private static boolean looksLikeHash(String s) {
        return s.length() >= 20 && s.matches("[A-Za-z0-9_\\-.]+") && !s.contains(" ");
    }

    private static boolean isHls(String u) {
        String p = u.toLowerCase(Locale.US);
        int q = p.indexOf('?');
        if (q > 0) p = p.substring(0, q);
        return p.endsWith(".m3u8") || p.contains(".m3u8?");
    }

    private void emit(long id, String action, String name, int pct, long size, String uri, long speed) {
        ReceiverState.Listener l = state.listener;
        if (l != null) l.onDownload(id, action, name, pct, size, uri, speed);
    }
}
