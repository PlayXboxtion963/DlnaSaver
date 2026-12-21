package com.example.dlnasaver;

import android.content.SharedPreferences;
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
    private static final String SERVER = "Linux/5.10 UPnP/1.1 DLNADOC/1.50 DLNASaver/1.4";
    /** 排查时改为 true，可用 adb logcat -s DLNASaver:V 查看完整 SOAP 序列；界面始终不显示日志。 */
    private static final boolean DEBUG = false;

    private static void dbg(String s) { if (DEBUG) Log.d(TAG, s); }

    private final ReceiverState state;
    private final Downloader downloader;
    /** 持久化订阅 SID / callback：控制点会缓存 SID 并跨App重启续订，丢失就会报「设备已被其他设备占用」。 */
    private final SharedPreferences sp;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<Subscriber> subscribers =
            Collections.synchronizedList(new ArrayList<Subscriber>());
    private volatile boolean running = true;
    private ServerSocket server;

    private static class Subscriber {
        String sid, callback;
        /** 订阅的是哪个服务的 eventSubURL：AVT / RC / CM，事件内容必须对应。 */
        String service = "AVT";
        int seq;
        long expire;
    }

    public UpnpHttpServer(ReceiverState state, Downloader downloader, SharedPreferences sp) {
        this.state = state;
        this.downloader = downloader;
        this.sp = sp;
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
                // 控制点（CyberGarage）每次重连都先抓描述；此时清掉上一轮残留会话，
                // 避免初始 LastChange 报 PLAYING 被判「设备已被其他设备占用」。
                state.onDescriptionRequest();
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
            subscribe(out, headers, path, socket.getInetAddress().getHostAddress());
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
        // 只有真正的控制动作才算「控制点还在操作」。查询类请求（GetTransportInfo 等）
        // 会被控制点周期性轮询，若也刷新活跃时间，残留的 PLAYING 会话就永远等不到空闲释放。
        String action = "";
        String sa = soapAction.replace("\"", "");
        int hash = sa.lastIndexOf('#');
        if (hash >= 0) action = sa.substring(hash + 1).trim();
        if (action.isEmpty()) action = guessAction(bodyText);
        if (isControlAction(action)) state.noteActivity();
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
                    dbg("LOAD uri=" + uri + " prev=" + state.transportState
                            + " active=" + state.isSessionActive());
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
                    dbg("SEEK unit=" + unit + " target=" + target + " ms=" + ms);
                    state.seekToMs(ms);
                    return "";
                }
                case "GetTransportInfo":
                    return tag("CurrentTransportState", state.transportState)
                            + tag("CurrentTransportStatus", state.transportStatus)
                            + tag("CurrentSpeed", "1");
                case "GetPositionInfo": {
                    // 与 upmpdcli 抓包逐字段对齐：空闲态所有媒体字段为空、计数为 0。
                    boolean active = state.isSessionActive();
                    String dur = active ? Util.formatHms(state.trackDurationMs) : "0:00:00";
                    String pos = Util.formatHms(state.positionMs());
                    return tag("Track", active ? "1" : "0") + tag("TrackDuration", dur)
                            + tag("TrackMetaData", active ? state.currentMetaData : "")
                            + tag("TrackURI", active ? state.currentUri : "")
                            + tag("RelTime", pos) + tag("AbsTime", pos)
                            + tag("RelCount", "0") + tag("AbsCount", "0");
                }
                case "GetMediaInfo": {
                    // 关键：空闲态 CurrentURI/CurrentURIMetaData 必须为空、PlayMedium=NONE，
                    // 否则控制点做占用探测会认为设备正被别的控制点使用。
                    boolean active = state.isSessionActive();
                    return tag("NrTracks", "1")
                            + tag("MediaDuration", active ? Util.formatHms(state.trackDurationMs) : "0:00:00")
                            + tag("CurrentURI", active ? state.currentUri : "")
                            + tag("CurrentURIMetaData", active ? state.currentMetaData : "")
                            + tag("NextURI", "") + tag("NextURIMetaData", "")
                            + tag("PlayMedium", active ? "NETWORK" : "NONE")
                            + tag("RecordMedium", "NOT_IMPLEMENTED")
                            + tag("WriteStatus", "NOT_IMPLEMENTED");
                }
                case "GetDeviceCapabilities":
                    return tag("PlayMedia", "NETWORK,HDD") + tag("RecMedia", "NOT_IMPLEMENTED")
                            + tag("RecQualityModes", "NOT_IMPLEMENTED");
                case "GetTransportSettings":
                    return tag("PlayMode", "NORMAL") + tag("RecQualityMode", "NOT_IMPLEMENTED");
                case "GetCurrentTransportActions":
                    // 空闲态与 upmpdcli 一致为 Next,Previous,Play；播放态为可暂停/停止/跳转
                    return tag("Actions", state.isSessionActive()
                            ? "Next,Previous,Pause,Stop,Seek" : "Next,Previous,Play");
                default:
                    return "";
            }
        }
        if (UpnpXml.CM.equals(serviceType)) {
            switch (action) {
                case "GetProtocolInfo":
                    return tag("Source", "") + tag("Sink", UpnpXml.SINK_PROTOCOLS);
                case "GetCurrentConnectionIDs":
                    // 与真实 MediaRenderer（upmpdcli）一致：始终有一个 ConnectionID 0。
                    return tag("ConnectionIDs", "0");
                case "GetCurrentConnectionInfo":
                    return tag("RcsID", "0") + tag("AVTransportID", "0")
                            + tag("ProtocolInfo", "")
                            + tag("PeerConnectionManager", "") + tag("PeerConnectionID", "-1")
                            + tag("Direction", "Input") + tag("Status", "Unknown");
                default:
                    return "";
            }
        }
        // RenderingControl
        switch (action) {
            case "GetVolume": return tag("CurrentVolume", "28");
            case "GetMute": return tag("CurrentMute", "0");
            default: return "";
        }
    }

    private static String tag(String name, String value) {
        return "<" + name + ">" + Util.xmlEscape(value) + "</" + name + ">";
    }

    /** 会改变播放状态/装载媒体的动作才算「有控制活动」，其余查询不续命。 */
    private static boolean isControlAction(String a) {
        switch (a) {
            case "SetAVTransportURI": case "SetNextAVTransportURI":
            case "Play": case "Stop": case "Pause": case "Seek":
            case "Next": case "Previous": case "SetPlayMode":
            case "SetVolume": case "SetMute":
                return true;
            default:
                return false;
        }
    }

    private static String guessAction(String body) {
        // SOAPAction 缺失时，从 Body 的第一个元素名推断
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<(?:\\w+:)?Body[^>]*>\\s*<(?:\\w+:)?(\\w+)")
                .matcher(body);
        return m.find() ? m.group(1) : "";
    }

    private void subscribe(OutputStream out, Map<String, String> headers, String path, String peerIp) {
        dbg("SUBSCRIBE HEADERS " + headers);
        // 新订阅前先清掉上次投屏残留的会话，避免初始 LastChange 报 PLAYING 被判"设备被占用"
        state.onSubscribe();
        String service = path.contains("RenderingControl") ? "RC"
                : path.contains("ConnectionManager") ? "CM" : "AVT";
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
        if (s == null && !sid.isEmpty()) {
            // 续订（带 SID、无 CALLBACK）但内存里没有该订阅：通常是 App 被重启/重装、
            // 或事件回调短暂不可达导致订阅被清掉。控制点此时仍认为订阅有效，若按规范
            // 回 412，CyberGarage 不会重新订阅，而是退化成 40ms 一次狂轮询
            // GetPositionInfo，随后判定「设备已被其他设备占用」。所以恢复订阅并接受该 SID。
            String cb = sp.getString("cb_" + service, "");
            if (cb.isEmpty()) cb = "http://" + peerIp + ":8058/evetSub";
            s = new Subscriber();
            s.sid = sid;
            s.callback = cb;
            s.service = service;
            s.seq = 0;
            synchronized (subscribers) { subscribers.add(s); }
            dbg("SUBSCRIBE RECOVER sid=" + sid + " svc=" + service + " cb=" + cb);
        }
        if (s == null && callback.startsWith("<") && callback.indexOf('>') > 1) {
            s = new Subscriber();
            // 确定性 SID：由 UDN + 服务派生，App 重启后不变，控制点缓存的 SID 始终有效。
            s.sid = "uuid:" + UUID.nameUUIDFromBytes(
                    (state.udn + "/" + service).getBytes(StandardCharsets.UTF_8)).toString();
            s.callback = callback.substring(1, callback.indexOf('>'));
            s.service = service;
            s.seq = 0;
            sp.edit().putString("sid_" + service, s.sid)
                    .putString("cb_" + service, s.callback).apply();
            // 同一服务的旧订阅（例如上一次会话遗留的 SID）不再保留，
            // 否则每 5 秒会向控制点推送两份 SEQ 不同的重复事件。
            synchronized (subscribers) {
                for (int i = subscribers.size() - 1; i >= 0; i--)
                    if (subscribers.get(i).service.equals(service)) subscribers.remove(i);
            }
        }
        if (s == null) {
            dbg("SUBSCRIBE REJECT 412 sid=" + sid + " cb=" + callback);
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
        dbg("SUBSCRIBE sid=" + s.sid + " svc=" + s.service + " cb=" + s.callback + " state=" + state.transportState);
        final Subscriber target = s;
        pool.execute(() -> sendEvent(target, true));
    }

    private void broadcastEvent() {
        // 与 upmpdcli 一致：只发变化的变量，不重发全套（含空 URI/元数据）；无变化时不发。
        final String xml = UpnpXml.deltaEvent(state.eventKind, state);
        state.eventKind = "";
        if (xml == null) return;
        final List<Subscriber> copy;
        synchronized (subscribers) { copy = new ArrayList<>(subscribers); }
        dbg("BROADCAST subs=" + copy.size() + " state=" + state.transportState);
        for (Subscriber s : copy) {
            if (s.expire < System.currentTimeMillis()) { subscribers.remove(s); continue; }
            if (!"AVT".equals(s.service)) continue; // RC/CM 状态不变，只在订阅时发初始事件
            pool.execute(() -> sendEvent(s, false, xml));
        }
    }

    private void sendEvent(Subscriber s, boolean initial) {
        sendEvent(s, initial, UpnpXml.eventFor(s.service, state));
    }

    private void sendEvent(Subscriber s, boolean initial, String xml) {
        if (xml == null || xml.isEmpty()) return;
        // 控制点的事件回调端口（网易云 8058）会在 SUBSCRIBE 之后稍晚才监听，
        // 立即发初始事件常被 ECONNREFUSED。稍等并重试，保证它收到完整初始状态。
        if (initial) try { Thread.sleep(200); } catch (Exception ignored) {}
        for (int attempt = 0; attempt < 3; attempt++) {
            if (sendEventOnce(s, initial, xml)) return;
            if (attempt < 2) try { Thread.sleep(500); } catch (Exception ignored) {}
        }
    }

    private boolean sendEventOnce(Subscriber s, boolean initial, String xml) {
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
            String firstLine;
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
                firstLine = new String(bos.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n")[0];
            }
            dbg("EVENT OK " + s.callback + " svc=" + s.service + " seq=" + seq
                    + " state=" + state.transportState + " resp=" + firstLine);
            return true;
        } catch (Exception e) {
            // 控制点退到后台被冻结时事件回调端口会短暂关闭，随后又恢复。
            // 不要因为一次失败就移除订阅：控制点仍持有 SID，续订时找不到订阅者
            // 会收到 412，进而退化成狂轮询并报「设备已被其他设备占用」。
            dbg("EVENT FAIL " + s.callback + " " + e.getMessage());
            return false;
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
