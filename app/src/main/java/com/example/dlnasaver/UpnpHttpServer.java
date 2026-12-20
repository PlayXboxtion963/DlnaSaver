package com.example.dlnasaver;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 内嵌 HTTP 服务：设备描述 XML、SCPD、AVTransport/ConnectionManager/RenderingControl
 * 的 SOAP 控制，以及 UPnP 事件订阅。收到 SetAVTransportURI 即触发下载，不播放。
 */
public class UpnpHttpServer implements Runnable {

    private static final String TAG = "DLNASaver";
    private static final String SERVER = "Linux/5.10 UPnP/1.0 DLNADOC/1.50 DLNASaver/1.0";
    /** 排查时改为 true，可用 adb logcat -s DLNASaver:V 查看完整 SOAP 序列；界面始终不显示日志。 */
    private static final boolean DEBUG = false;

    private static void dbg(String s) { if (DEBUG) Log.d(TAG, s); }
    private static final String SINK_PROTOCOLS =
            "http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_MP_HD_720p_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0,"
                    + "http-get:*:video/mp4:*,http-get:*:video/x-matroska:*,http-get:*:video/avi:*,"
                    + "http-get:*:video/*:*,http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_CI=0,"
                    + "http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*,http-get:*:audio/*:*,"
                    + "http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_OP=01;DLNA.ORG_CI=0,"
                    + "http-get:*:image/jpeg:*,http-get:*:image/png:*,http-get:*:image/*:*,"
                    + "http-get:*:*:*";

    private final ReceiverState state;
    private final Downloader downloader;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<Subscriber> subscribers =
            Collections.synchronizedList(new ArrayList<Subscriber>());
    private volatile boolean running = true;
    private ServerSocket server;

    private static class Subscriber {
        String sid, callback;
        int seq;
        long expire;
    }

    public UpnpHttpServer(ReceiverState state, Downloader downloader) {
        this.state = state;
        this.downloader = downloader;
    }

    @Override
    public void run() {
        try {
            for (int p = 8192; p < 8202; p++) {
                try {
                    ServerSocket s = new ServerSocket();
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress(p));
                    server = s;
                    state.httpPort = p;
                    break;
                } catch (Exception ignored) {}
            }
            if (server == null) throw new Exception("8192-8201 端口均被占用");
            state.eventSender = this::broadcastEvent;
            state.log("UPnP HTTP 服务已启动: http://" + Util.getLocalIpv4() + ":" + state.httpPort);
            state.statusChanged();
            startTicker();
            while (running) {
                Socket c = server.accept();
                c.setSoTimeout(15000);
                pool.execute(() -> {
                    try { handle(c); } catch (Exception e) {
                        state.log("HTTP 处理异常: " + e);
                    } finally { try { c.close(); } catch (Exception ignored) {} }
                });
            }
        } catch (Exception e) {
            if (running) state.log("HTTP 服务异常: " + e);
        } finally {
            state.log("UPnP HTTP 服务已停止");
        }
    }

    public void stop() {
        running = false;
        if (server != null) try { server.close(); } catch (Exception ignored) {}
        pool.shutdownNow();
        subscribers.clear();
    }

    /**
     * 每秒推进一次状态机（装载→播放→曲目结束释放设备），并周期性广播 LastChange 进度事件，
     * 让控制点看到"正在正常播放"以及"播放结束后设备已空闲"。
     */
    private void startTicker() {
        Thread t = new Thread(() -> {
            int tick = 0;
            while (running) {
                try { Thread.sleep(1000); } catch (Exception e) { break; }
                if (!running) break;
                String before = state.transportState;
                state.tick();
                if (!before.equals(state.transportState))
                    dbg("TICK " + before + " -> " + state.transportState);
                if (++tick % 5 == 0) {
                    Runnable r = state.eventSender;
                    if (r != null) r.run();
                }
            }
        }, "upnp-ticker");
        t.setDaemon(true);
        t.start();
    }

    private void handle(Socket socket) throws Exception {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            head.write(b);
            byte[] h = head.toByteArray();
            int n = h.length;
            if (n >= 4 && h[n - 4] == '\r' && h[n - 3] == '\n'
                    && h[n - 2] == '\r' && h[n - 1] == '\n') break;
            if (n > 64 * 1024) break;
        }
        String rawHead = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = rawHead.split("\\r?\\n");
        if (lines.length == 0) return;
        String[] request = lines[0].split(" ");
        if (request.length < 2) return;
        String method = request[0].toUpperCase(Locale.US);
        String path = request[1];
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0) headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
                    lines[i].substring(c + 1).trim());
        }
        int len = 0;
        try { len = Integer.parseInt(headers.getOrDefault("content-length", "0")); } catch (Exception ignored) {}
        byte[] body = new byte[Math.max(0, Math.min(len, 4 * 1024 * 1024))];
        readFully(in, body);
        String bodyText = new String(body, StandardCharsets.UTF_8);
        dbg("REQ " + method + " " + path + " len=" + len + " from=" + socket.getInetAddress());

        OutputStream out = socket.getOutputStream();
        if ("GET".equals(method) || "HEAD".equals(method)) {
            if (path.equals("/description.xml")) {
                write(out, 200, "text/xml; charset=\"utf-8\"",
                        UpnpXml.description(state, Util.getLocalIpv4()).getBytes(StandardCharsets.UTF_8),
                        "EXT:\r\nX-DLNADOC: DMR-1.50\r\n", "GET".equals(method));
            } else if (path.equalsIgnoreCase("/AVTransport/scpd.xml")) {
                write(out, 200, "text/xml; charset=\"utf-8\"",
                        UpnpXml.avTransportScpd().getBytes(StandardCharsets.UTF_8), "", "GET".equals(method));
            } else if (path.equalsIgnoreCase("/ConnectionManager/scpd.xml")) {
                write(out, 200, "text/xml; charset=\"utf-8\"",
                        UpnpXml.connectionManagerScpd().getBytes(StandardCharsets.UTF_8), "", "GET".equals(method));
            } else if (path.equalsIgnoreCase("/RenderingControl/scpd.xml")) {
                write(out, 200, "text/xml; charset=\"utf-8\"",
                        UpnpXml.renderingControlScpd().getBytes(StandardCharsets.UTF_8), "", "GET".equals(method));
            } else if (path.equals("/") || path.equals("/index.html")) {
                String html = "<html><body><h3>DLNASaver</h3><p>MediaRenderer (download-only)</p>"
                        + "<p>" + Util.xmlEscape(state.friendlyName) + " / " + state.udn + "</p>"
                        + "<p>CurrentURI: " + Util.xmlEscape(state.currentUri) + "</p></body></html>";
                write(out, 200, "text/html; charset=\"utf-8\"", html.getBytes(StandardCharsets.UTF_8), "", "GET".equals(method));
            } else {
                write(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8), "", "GET".equals(method));
            }
        } else if ("POST".equals(method)) {
            if (path.equalsIgnoreCase("/AVTransport/control")) {
                soap(out, UpnpXml.AVT, headers.getOrDefault("soapaction", ""), bodyText);
            } else if (path.equalsIgnoreCase("/ConnectionManager/control")) {
                soap(out, UpnpXml.CM, headers.getOrDefault("soapaction", ""), bodyText);
            } else if (path.equalsIgnoreCase("/RenderingControl/control")) {
                soap(out, UpnpXml.RC, headers.getOrDefault("soapaction", ""), bodyText);
            } else {
                write(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8), "", true);
            }
        } else if ("SUBSCRIBE".equals(method)) {
            subscribe(out, headers);
        } else if ("UNSUBSCRIBE".equals(method)) {
            String sid = headers.getOrDefault("sid", "");
            synchronized (subscribers) {
                for (int i = subscribers.size() - 1; i >= 0; i--)
                    if (subscribers.get(i).sid.equals(sid)) subscribers.remove(i);
            }
            write(out, 200, "text/plain", new byte[0], "", true);
        } else {
            write(out, 405, "text/plain", "Method Not Allowed".getBytes(StandardCharsets.UTF_8), "", true);
        }
        out.flush();
    }

    private void soap(OutputStream out, String serviceType, String soapAction, String bodyText) {
        state.noteActivity();
        String action = "";
        String sa = soapAction.replace("\"", "");
        int hash = sa.lastIndexOf('#');
        if (hash >= 0) action = sa.substring(hash + 1).trim();
        if (action.isEmpty()) action = guessAction(bodyText);
        dbg("SOAP " + action + " state=" + state.transportState
                + " uri=" + (state.currentUri.isEmpty() ? "-" : "set"));
        String inner;
        try {
            inner = dispatch(serviceType, action, bodyText);
        } catch (Exception e) {
            dbg("SOAP FAULT " + action + " " + e);
            byte[] fault = UpnpXml.soapFault("Client", e.toString()).getBytes(StandardCharsets.UTF_8);
            write(out, 500, "text/xml; charset=\"utf-8\"", fault, "EXT:\r\n", true);
            return;
        }
        byte[] resp = UpnpXml.soapResponse(serviceType, action, inner).getBytes(StandardCharsets.UTF_8);
        write(out, 200, "text/xml; charset=\"utf-8\"", resp, "EXT:\r\n", true);
    }

    private String dispatch(String serviceType, String action, String body) {
        if (UpnpXml.AVT.equals(serviceType)) {
            switch (action) {
                case "SetAVTransportURI": {
                    String uri = Util.unescapeDeep(Util.extractTagDeep(body, "CurrentURI"));
                    String meta = Util.unescapeDeep(Util.extractTagDeep(body, "CurrentURIMetaData"));
                    if (uri.isEmpty()) uri = Util.extractTagDeep(meta, "res"); // 部分控制点只发 DIDL 元数据
                    // 规范：SetAVTransportURI 只装载媒体，状态应为 STOPPED；Play 才进入 PLAYING
                    state.loadMedia(uri, meta);
                    String title = Util.didlTitle(meta);
                    state.log("收到投屏: " + (title.isEmpty() ? uri : title));
                    downloader.enqueue(uri, title, meta);
                    return "";
                }
                case "Play": {
                    state.beginPlay();
                    if (!state.currentUri.isEmpty())
                        downloader.enqueue(state.currentUri, Util.didlTitle(state.currentMetaData),
                                state.currentMetaData);
                    return "";
                }
                case "Pause": state.setTransportState("PAUSED_PLAYBACK"); return "";
                case "Stop": state.endPlayback(); return "";
                case "Seek": {
                    String unit = Util.extractTagDeep(body, "Unit");
                    String target = Util.extractTagDeep(body, "Target");
                    long ms = ("REL_TIME".equalsIgnoreCase(unit) || "ABS_TIME".equalsIgnoreCase(unit))
                            ? Util.parseDurationMs(target) : 0;
                    state.seekToMs(ms);
                    return "";
                }
                case "GetTransportInfo":
                    return tag("CurrentTransportState", state.transportState)
                            + tag("CurrentTransportStatus", state.transportStatus)
                            + tag("CurrentSpeed", "1");
                case "GetPositionInfo": {
                    boolean active = state.isSessionActive();
                    String dur = active ? Util.formatHms(state.trackDurationMs) : "00:00:00";
                    String pos = Util.formatHms(state.positionMs());
                    return tag("Track", active ? "1" : "0") + tag("TrackDuration", dur)
                            + tag("TrackMetaData", state.currentMetaData)
                            + tag("TrackURI", state.currentUri)
                            + tag("RelTime", pos) + tag("AbsTime", pos)
                            + tag("RelCount", "2147483647") + tag("AbsCount", "2147483647");
                }
                case "GetMediaInfo": {
                    boolean active = state.isSessionActive();
                    return tag("NrTracks", active ? "1" : "0")
                            + tag("MediaDuration", active ? Util.formatHms(state.trackDurationMs) : "00:00:00")
                            + tag("CurrentURI", state.currentUri)
                            + tag("CurrentURIMetaData", state.currentMetaData)
                            + tag("NextURI", "") + tag("NextURIMetaData", "")
                            + tag("PlayMedium", "NETWORK") + tag("RecordMedium", "NOT_IMPLEMENTED")
                            + tag("WriteStatus", "NOT_IMPLEMENTED");
                }
                case "GetDeviceCapabilities":
                    return tag("PlayMedia", "NETWORK") + tag("RecMedia", "NOT_IMPLEMENTED")
                            + tag("RecQualityModes", "NOT_IMPLEMENTED");
                case "GetTransportSettings":
                    return tag("PlayMode", "NORMAL") + tag("RecQualityMode", "NOT_IMPLEMENTED");
                case "GetCurrentTransportActions":
                    return tag("Actions", "Play,Stop,Pause,Seek,Next,Previous");
                default:
                    return "";
            }
        }
        if (UpnpXml.CM.equals(serviceType)) {
            switch (action) {
                case "GetProtocolInfo":
                    return tag("Source", "") + tag("Sink", SINK_PROTOCOLS);
                case "GetCurrentConnectionIDs":
                    return tag("ConnectionIDs", "0");
                case "GetCurrentConnectionInfo":
                    return tag("RcsID", "-1") + tag("AVTransportID", "0")
                            + tag("ProtocolInfo", "http-get:*:*:*")
                            + tag("PeerConnectionManager", "") + tag("PeerConnectionID", "-1")
                            + tag("Direction", "Input") + tag("Status", "OK");
                default:
                    return "";
            }
        }
        // RenderingControl
        switch (action) {
            case "GetVolume": return tag("CurrentVolume", "50");
            case "GetMute": return tag("CurrentMute", "0");
            default: return "";
        }
    }

    private static String tag(String name, String value) {
        return "<" + name + ">" + Util.xmlEscape(value) + "</" + name + ">";
    }

    private static String guessAction(String body) {
        // SOAPAction 缺失时，从 Body 的第一个元素名推断
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<(?:\\w+:)?Body[^>]*>\\s*<(?:\\w+:)?(\\w+)")
                .matcher(body);
        return m.find() ? m.group(1) : "";
    }

    private void subscribe(OutputStream out, Map<String, String> headers) {
        // 新订阅前先清掉上次投屏残留的会话，避免初始 LastChange 报 PLAYING 被判"设备被占用"
        state.onSubscribe();
        String callback = headers.getOrDefault("callback", "");
        String sid = headers.getOrDefault("sid", "");
        int timeout = 1800;
        String t = headers.getOrDefault("timeout", "");
        if (t.toLowerCase(Locale.US).startsWith("second-")) {
            try { timeout = Integer.parseInt(t.substring(7).trim()); } catch (Exception ignored) {}
        }
        Subscriber s = null;
        if (!sid.isEmpty()) {
            synchronized (subscribers) {
                for (Subscriber x : subscribers) if (x.sid.equals(sid)) { s = x; break; }
            }
        }
        if (s == null && callback.startsWith("<") && callback.indexOf('>') > 1) {
            s = new Subscriber();
            s.sid = "uuid:" + UUID.randomUUID().toString();
            s.callback = callback.substring(1, callback.indexOf('>'));
            s.seq = 0;
        }
        if (s == null) {
            write(out, 412, "text/plain", "Precondition Failed".getBytes(StandardCharsets.UTF_8), "", true);
            return;
        }
        s.expire = System.currentTimeMillis() + timeout * 1000L;
        synchronized (subscribers) { if (!subscribers.contains(s)) subscribers.add(s); }
        String resp = "HTTP/1.1 200 OK\r\n"
                + "SERVER: " + SERVER + "\r\n"
                + "SID: " + s.sid + "\r\n"
                + "TIMEOUT: Second-" + timeout + "\r\n"
                + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n"
                + "CONTENT-LENGTH: 0\r\n"
                + "Connection: close\r\n\r\n";
        try { out.write(resp.getBytes(StandardCharsets.ISO_8859_1)); out.flush(); } catch (Exception ignored) {}
        dbg("SUBSCRIBE sid=" + s.sid + " cb=" + s.callback + " state=" + state.transportState);
        final Subscriber target = s;
        pool.execute(() -> sendEvent(target, UpnpXml.lastChangeEvent(state), true));
    }

    private void broadcastEvent() {
        final String xml = UpnpXml.lastChangeEvent(state);
        final List<Subscriber> copy;
        synchronized (subscribers) { copy = new ArrayList<>(subscribers); }
        dbg("BROADCAST subs=" + copy.size() + " state=" + state.transportState);
        for (Subscriber s : copy) {
            if (s.expire < System.currentTimeMillis()) { subscribers.remove(s); continue; }
            pool.execute(() -> sendEvent(s, xml, false));
        }
    }

    private void sendEvent(Subscriber s, String xml, boolean initial) {
        try {
            URL u = new URL(s.callback);
            String path = u.getPath().isEmpty() ? "/" : u.getPath();
            int port = u.getPort() > 0 ? u.getPort() : 80;
            byte[] data = xml.getBytes(StandardCharsets.UTF_8);
            int seq;
            synchronized (subscribers) { seq = initial ? 0 : ++s.seq; }
            String req = "NOTIFY " + path + " HTTP/1.1\r\n"
                    + "HOST: " + u.getHost() + ":" + port + "\r\n"
                    + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n"
                    + "NT: upnp:event\r\n"
                    + "NTS: upnp:propchange\r\n"
                    + "SID: " + s.sid + "\r\n"
                    + "SEQ: " + seq + "\r\n"
                    + "CONTENT-LENGTH: " + data.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            try (Socket sock = new Socket()) {
                sock.connect(new InetSocketAddress(u.getHost(), port), 2000);
                sock.setSoTimeout(3000);
                OutputStream os = sock.getOutputStream();
                os.write(req.getBytes(StandardCharsets.ISO_8859_1));
                os.write(data);
                os.flush();
                InputStream is = sock.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int n;
                try { while ((n = is.read(buf)) != -1) bos.write(buf, 0, n); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            dbg("EVENT FAIL " + s.callback + " " + e.getMessage());
        }
    }

    private void write(OutputStream out, int code, String contentType, byte[] body,
                       String extra, boolean includeBody) {
        String reason = code == 200 ? "OK" : code == 404 ? "Not Found"
                : code == 405 ? "Method Not Allowed" : code == 412 ? "Precondition Failed"
                : code == 500 ? "Internal Server Error" : "OK";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "SERVER: " + SERVER + "\r\n"
                + "CONTENT-TYPE: " + contentType + "\r\n"
                + "CONTENT-LENGTH: " + body.length + "\r\n"
                + extra
                + "Connection: close\r\n\r\n";
        try {
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            if (includeBody) out.write(body);
            out.flush();
        } catch (Exception ignored) {}
    }

    private static void readFully(InputStream in, byte[] dst) throws Exception {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) break;
            off += n;
        }
    }
}
