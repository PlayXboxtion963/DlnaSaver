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
        /** id 唯一标识一次下载任务；action: queued | start | progress | done | error；speed 为字节/秒。 */
        void onDownload(long id, String action, String name, int percent, long size, String uri, long speed);
    }

    /** DIDL 未提供 duration 时的默认曲目时长（4 分钟）。 */
    public static final long DEFAULT_DURATION_MS = 4 * 60 * 1000L;
    /**
     * 只发 SetAVTransportURI、不发 Play 的控制点，兜底自动进入 PLAYING。
     * 不能太短：网易云在 SetAVTransportURI 后还会先查询状态/订阅，若此时已自作主张
     * PLAYING 且 CurrentURI 非空，会被判定为「设备已被其他设备占用」。给足正常流程时间。
     */
    public static final long AUTO_PLAY_DELAY_MS = 8000L;
    /** 长时间没有任何 SOAP 控制活动（控制点退出/断网）后释放会话。 */
    public static final long IDLE_RELEASE_MS = 25 * 1000L;
    /** 新订阅时若距上次控制动作超过该值，先释放残留会话。 */
    public static final long SUBSCRIBE_STALE_MS = 5000L;
    /**
     * 重新抓设备描述时，只有距上次「控制动作」超过该值才释放残留会话。
     * 不能无条件释放：控制点会在投屏过程中刷新描述，无条件清空会抹掉正在进行的播放，
     * 反而让控制点报「设备已被其他设备占用」。
     */
    public static final long DESCRIPTION_STALE_MS = 15000L;

    public volatile String currentUri = "";
    public volatile String currentMetaData = "";
    public volatile String currentTitle = "";
    public volatile String transportState = "STOPPED";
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
    /** 最近一次状态变化的原因，供 UpnpHttpServer 生成增量 LastChange 事件。 */
    public volatile String eventKind = "";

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
        eventKind = "load";
        setTransportState("STOPPED");
    }

    /** Play 动作或自动兜底：进入 PLAYING。 */
    public void beginPlay() {
        if (!sessionActive) return;
        playStarted = true;
        noteActivity();
        eventKind = "play";
        setTransportState("PLAYING");
    }

    /**
     * 一轮播放结束 / Stop / 控制点断开：清空 URI 与元数据，回到空闲。
     * 与真实 MediaRenderer（upmpdcli）抓包对比后确认：停止后 GetMediaInfo 的
     * CurrentURI/CurrentURIMetaData、GetPositionInfo 的 TrackURI/TrackMetaData、
     * LastChange 事件里的 AVTransportURI 等**全部为空**，PlayMedium=NONE。
     * 之前保留上一首歌的元数据，控制点做占用探测时会看到"设备上还有别人的歌"，
     * 从而弹「DLNA设备已被其他设备占用」。
     */
    public void endPlayback() {
        if (!sessionActive && "STOPPED".equals(transportState)) return;
        sessionActive = false;
        playStarted = false;
        currentUri = "";
        currentMetaData = "";
        currentTitle = "";
        trackDurationMs = DEFAULT_DURATION_MS;
        anchorMs = 0;
        anchorWallMs = System.currentTimeMillis();
        noteActivity();
        eventKind = "stop";
        setTransportState("STOPPED");
    }

    /** 新事件订阅：清掉陈旧残留会话，保证初始 LastChange 报的是空闲态。 */
    public void onSubscribe() {
        if (sessionActive && System.currentTimeMillis() - lastActivityWallMs > SUBSCRIBE_STALE_MS) {
            endPlayback();
        }
        noteActivity();
    }

    /**
     * 控制点重新 GET description.xml（CyberGarage 每次重连都会做）时调用。
     * 若上一轮会话已经静默，说明控制点已离开又回来，此时必须释放 PLAYING 残留态与
     * CurrentURI，否则订阅后的初始 LastChange 会报「正在播放」，被判定为设备被占用。
     */
    public void onDescriptionRequest() {
        // 只在上一轮确实已经静默很久时才清理；进行中的投屏不受影响。
        if (sessionActive && System.currentTimeMillis() - lastActivityWallMs > DESCRIPTION_STALE_MS) {
            endPlayback();
        }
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
        eventKind = "seek";
        Runnable r = eventSender;
        if (r != null) r.run();
    }

    public void statusChanged() {
        Listener l = listener;
        if (l != null) l.onStatus();
    }
}
