package com.example.dlnasaver;

/**
 * 渲染器共享状态：SSDP / HTTP-SOAP / 服务 / 下载器都读写这里，并维护一套"假装播放"的状态机。
 *
 * 按 UPnP AVTransport 规范：
 *   SetAVTransportURI -> STOPPED（装载媒体，尚未播放）
 *   Play              -> PLAYING
 *   Stop / 曲目播完   -> NO_MEDIA_PRESENT（释放设备，并清空 CurrentURI）
 *
 * 之前收到 SetAVTransportURI 就直接 PLAYING 且永不释放，控制点（网易云等）在订阅、
 * GetTransportInfo 或再次投屏时看到 "PLAYING + 非空 CurrentURI"，就会提示"设备被占用"。
 */
public class ReceiverState {

    public interface Listener {
        void onLog(String line);
        void onStatus();
        void onTransportState(String state);
        /** action: start | progress | done | error */
        void onDownload(String action, String name, int percent, long size, String uri);
    }

    /** DIDL 未提供 duration 时的默认曲目时长（4 分钟）。 */
    public static final long DEFAULT_DURATION_MS = 4 * 60 * 1000L;
    /** 只发 SetAVTransportURI、不发 Play 的控制点，兜底自动进入 PLAYING。 */
    public static final long AUTO_PLAY_DELAY_MS = 1200L;
    /** 长时间没有任何 SOAP 控制活动（控制点退出/断网）后释放会话。 */
    public static final long IDLE_RELEASE_MS = 60 * 1000L;
    /** 新订阅时若距上次 SOAP 活动超过该值，先释放残留会话。 */
    public static final long SUBSCRIBE_STALE_MS = 8000L;

    public volatile String currentUri = "";
    public volatile String currentMetaData = "";
    public volatile String currentTitle = "";
    public volatile String transportState = "NO_MEDIA_PRESENT";
    public volatile String transportStatus = "OK";
    public volatile String friendlyName = "DLNA投屏下载器";
    public volatile String udn = "uuid:00000000-0000-0000-0000-000000000000";
    public volatile int httpPort = 8192;
    /**
     * BOOTID 固定不变：网易云用的 CyberGarage/CyberLink 在 stop() 后不清除设备节点缓存，
     * 若每次启动改 BOOTID 会让控制点缓存失效、卡在"设备已被占用"的旧状态。
     * UDN 已持久化，配合周期性 alive 通知即可保持设备描述稳定。
     */
    public volatile int bootId = 1;

    /** 曲目时长，仅用于给控制点一个正常的进度条。 */
    public volatile long trackDurationMs = DEFAULT_DURATION_MS;

    /** anchorMs 是 anchorWallMs 时刻的播放位置；PLAYING 时按 1x 真实时间前进。 */
    private volatile long anchorMs = 0;
    private volatile long anchorWallMs = System.currentTimeMillis();
    private volatile long lastActivityWallMs = System.currentTimeMillis();
    private volatile long loadedWallMs = 0;
    private volatile boolean sessionActive = false;
    private volatile boolean playStarted = false;

    public volatile Listener listener;
    /** 由 UpnpHttpServer 设置，用于状态变化时向订阅者发送 UPnP 事件。 */
    public volatile Runnable eventSender;

    /** 日志已关闭：界面不再显示运行日志，也避免 SOAP 请求刷屏。仅保留错误到 logcat 便于排查。 */
    public void log(String msg) { if (msg != null && msg.startsWith("下载失败")) android.util.Log.e("DLNASaver", msg); }

    /** 假装播放的进度：与下载完全无关，只按真实时间 1x 递增。 */
    public long positionMs() {
        long d = trackDurationMs > 0 ? trackDurationMs : DEFAULT_DURATION_MS;
        String s = transportState;
        if ("STOPPED".equals(s) || "NO_MEDIA_PRESENT".equals(s)) return 0;
        long pos = anchorMs;
        if ("PLAYING".equals(s)) pos += System.currentTimeMillis() - anchorWallMs;
        return ((pos % d) + d) % d;
    }

    /** 每次 SOAP 控制请求都刷新活跃时间；控制点断线后据此超时释放。 */
    public void noteActivity() { lastActivityWallMs = System.currentTimeMillis(); }

    /** 装载新曲目：按规范进入 STOPPED，不立刻 PLAYING。 */
    public void loadMedia(String uri, String meta) {
        currentUri = uri == null ? "" : uri;
        currentMetaData = meta == null ? "" : meta;
        currentTitle = Util.didlTitle(currentMetaData);
        long dur = Util.parseDurationMs(Util.extractAttrDeep(currentMetaData, "res", "duration"));
        trackDurationMs = dur > 1000 && dur < 24L * 3600 * 1000 ? dur : DEFAULT_DURATION_MS;
        anchorMs = 0;
        anchorWallMs = System.currentTimeMillis();
        loadedWallMs = System.currentTimeMillis();
        sessionActive = true;
        playStarted = false;
        noteActivity();
        setTransportState("STOPPED");
    }

    /** Play 动作或自动兜底：进入 PLAYING。 */
    public void beginPlay() {
        if (!sessionActive) return;
        playStarted = true;
        noteActivity();
        setTransportState("PLAYING");
    }

    /**
     * 一轮播放结束 / Stop / 控制点断开：清空 URI 与元数据，回到空闲。
     * setTransportState 会触发 LastChange 事件，让控制点立刻知道"播放结束、设备已释放"。
     */
    public void endPlayback() {
        if (!sessionActive && "NO_MEDIA_PRESENT".equals(transportState)) return;
        sessionActive = false;
        playStarted = false;
        currentUri = "";
        currentMetaData = "";
        currentTitle = "";
        anchorMs = 0;
        anchorWallMs = System.currentTimeMillis();
        noteActivity();
        setTransportState("NO_MEDIA_PRESENT");
    }

    /** 新事件订阅：清掉陈旧残留会话，保证初始 LastChange 报的是空闲态。 */
    public void onSubscribe() {
        if (sessionActive && System.currentTimeMillis() - lastActivityWallMs > SUBSCRIBE_STALE_MS) {
            endPlayback();
        }
        noteActivity();
    }

    /** 由 UpnpHttpServer 的 1s ticker 调用：推进状态机、在曲目末尾释放设备。 */
    public void tick() {
        if (!sessionActive) return;
        long now = System.currentTimeMillis();
        if ("STOPPED".equals(transportState) && !playStarted
                && now - loadedWallMs >= AUTO_PLAY_DELAY_MS) {
            beginPlay();   // 控制点只发 SetAVTransportURI 时兜底，保证进度正常递增
            return;
        }
        if (now - lastActivityWallMs >= IDLE_RELEASE_MS) {
            endPlayback();
            return;
        }
        if ("PLAYING".equals(transportState)) {
            long d = trackDurationMs > 0 ? trackDurationMs : DEFAULT_DURATION_MS;
            if (anchorMs + (now - anchorWallMs) >= d) endPlayback();
        }
    }

    public boolean isSessionActive() { return sessionActive; }

    public void setTransportState(String s) {
        long pos = positionMs();
        transportState = s;
        anchorMs = ("PLAYING".equals(s) || "PAUSED_PLAYBACK".equals(s)) ? pos : 0;
        anchorWallMs = System.currentTimeMillis();
        Listener l = listener;
        if (l != null) l.onTransportState(s);
        Runnable r = eventSender;
        if (r != null) r.run();
    }

    /** 控制点拖动进度条时同步时钟。 */
    public void seekToMs(long ms) {
        long d = trackDurationMs > 0 ? trackDurationMs : DEFAULT_DURATION_MS;
        anchorMs = Math.max(0, Math.min(d, ms));
        anchorWallMs = System.currentTimeMillis();
        Runnable r = eventSender;
        if (r != null) r.run();
    }

    public void statusChanged() {
        Listener l = listener;
        if (l != null) l.onStatus();
    }
}
