package com.example.dlnasaver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** 前台服务：持有组播锁，驱动 SSDP + UPnP HTTP/SOAP + 下载器。 */
public class DlnaReceiverService extends Service implements ReceiverState.Listener {

    private static final String CHANNEL = "dlnasaver";
    private static final int NOTIFICATION_ID = 1;
    private static final String P = "com.example.dlnasaver.";

    public static final String ACTION_START = P + "START";
    public static final String ACTION_STOP = P + "STOP";
    public static final String ACTION_STATUS = P + "STATUS";
    public static final String ACTION_DOWNLOAD = P + "DOWNLOAD";
    public static final String ACTION_CANCEL = P + "CANCEL";

    private static volatile boolean running = false;
    public static boolean isRunning() { return running; }

    private ReceiverState state;
    private Downloader downloader;
    private UpnpHttpServer httpServer;
    private Ssdp ssdp;
    private Thread httpThread, ssdpThread;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;
    private MediaSession mediaSession;
    private NotificationManager notificationManager;
    private volatile String lastDownload = "";
    private volatile int lastPercent = 0;

    /** 活跃下载任务，供通知汇总与 Activity 重建时恢复列表；只在服务线程/主线程简单同步访问。 */
    private static class Task {
        String name;
        int percent;
        boolean waiting;
        long speed;
        Task(String name, int percent, boolean waiting) {
            this.name = name; this.percent = percent; this.waiting = waiting;
        }
    }
    private final LinkedHashMap<Long, Task> tasks = new LinkedHashMap<>();

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, DlnaReceiverService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, DlnaReceiverService.class).setAction(ACTION_STOP));
    }

    /** 取消指定下载任务。服务用 startService 传递命令，onStartCommand 里转给下载器。 */
    public static void cancel(Context ctx, long id) {
        Intent i = new Intent(ctx, DlnaReceiverService.class).setAction(ACTION_CANCEL);
        i.putExtra("id", id);
        ctx.startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CHANNEL, "DLNA投屏下载器",
                    NotificationManager.IMPORTANCE_LOW);
            c.setDescription("接收投屏并下载媒体文件");
            notificationManager.createNotificationChannel(c);
        }
        state = new ReceiverState();
        state.listener = this;
        state.udn = Util.getUdn(this);
        state.friendlyName = "DLNA投屏下载器";
        downloader = new Downloader(this, state);
        httpServer = new UpnpHttpServer(state, downloader,
                getSharedPreferences("dlnasaver", MODE_PRIVATE));
        ssdp = new Ssdp(state);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
            if (downloader != null) downloader.cancel(intent.getLongExtra("id", -1));
            return START_STICKY;
        }
        if (!running) startReceiver();
        return START_STICKY;
    }

    private void startReceiver() {
        running = true;
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            multicastLock = wm.createMulticastLock("DLNASaver");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DLNASaver:receiver");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Exception e) {
            state.log("获取组播/唤醒锁失败: " + e);
        }
        // 真我/OPlus 的 Hans 冻结器会在 App 进后台 3 秒后冻结进程（连前台服务也冻），
        // 冻结后 SSDP 停止广播、控制点重新发现设备就报「已被其他设备占用」。
        // 挂一个活跃的媒体会话，让系统把它当作"正在播放的媒体应用"豁免后台冻结。
        try {
            mediaSession = new MediaSession(this, "DLNASaver");
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                    .build());
            mediaSession.setActive(true);
        } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification("正在启动…", -1),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification("正在启动…", -1));
        }
        httpThread = new Thread(httpServer, "upnp-http");
        httpThread.start();
        ssdpThread = new Thread(ssdp, "ssdp");
        ssdpThread.start();
        state.log("===== DLNA 接收器启动 =====");
        state.log("设备名: " + state.friendlyName + " / " + state.udn);
        sendStatus();
    }

    private void shutdown() {
        running = false;
        if (ssdp != null) ssdp.stop();
        if (httpServer != null) httpServer.stop();
        if (downloader != null) downloader.shutdown();
        if (mediaSession != null) {
            try { mediaSession.setActive(false); mediaSession.release(); } catch (Exception ignored) {}
            mediaSession = null;
        }
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        state.eventSender = null;
        synchronized (tasks) { tasks.clear(); }
        state.endPlayback();
        state.log("===== DLNA 接收器停止 =====");
        sendStatus();
    }

    @Override
    public void onDestroy() {
        if (running) shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---------- ReceiverState.Listener ----------

    @Override
    public void onLog(String line) { /* 日志已关闭 */ }

    @Override
    public void onStatus() { sendStatus(); }

    @Override
    public void onTransportState(String s) {
        if ("PLAYING".equals(s)) {
            notificationManager.notify(NOTIFICATION_ID, notification("正在接收/下载…", -1));
        }
    }

    @Override
    public void onDownload(long id, String action, String name, int percent, long size, String uri, long speed) {
        Bundle b = new Bundle();
        b.putLong("id", id);
        b.putString("action", action);
        b.putString("name", name);
        b.putInt("percent", percent);
        b.putLong("size", size);
        b.putString("uri", uri);
        b.putLong("speed", speed);
        broadcast(ACTION_DOWNLOAD, b);
        synchronized (tasks) {
            switch (action) {
                case "queued":
                    tasks.put(id, new Task(name, 0, true));
                    break;
                case "start":
                    tasks.put(id, new Task(name, 0, false));
                    break;
                case "progress": {
                    Task t = tasks.get(id);
                    if (t == null) { t = new Task(name, percent, false); tasks.put(id, t); }
                    else { t.name = name; t.percent = percent; t.waiting = false; }
                    t.speed = speed;
                    break;
                }
                case "done":
                case "error":
                case "cancelled":
                    tasks.remove(id);
                    break;
            }
        }
        switch (action) {
            case "queued":
            case "start":
            case "progress":
                lastDownload = name;
                lastPercent = percent;
                notifyAggregate();
                break;
            case "cancelled":
                if (activeCount() > 0) notifyAggregate();
                else notificationManager.notify(NOTIFICATION_ID, notification("已取消下载", -1));
                break;
            case "done":
                // 下载完成不改状态：由 AVTransport 状态机在曲目末尾自然结束并释放设备
                if (activeCount() > 0) {
                    notifyAggregate();
                } else {
                    lastPercent = 100;
                    notificationManager.notify(NOTIFICATION_ID,
                            notification("已保存 " + name + " (" + Util.humanSize(size) + ")", -1));
                }
                break;
            case "error":
                if (activeCount() > 0) notifyAggregate();
                else notificationManager.notify(NOTIFICATION_ID, notification("下载失败: " + name, -1));
                break;
        }
    }

    private int activeCount() { synchronized (tasks) { return tasks.size(); } }

    /**
     * 通知栏只显示一个进度，多任务时若跟着最后一个事件走就会来回乱跳。
     * 这里用所有活跃任务的平均进度做汇总，单任务时保持原来的「歌名 · N%」。
     */
    private void notifyAggregate() {
        String text;
        int progress;
        synchronized (tasks) {
            int n = tasks.size();
            if (n == 0) return;
            if (n == 1) {
                Task t = tasks.values().iterator().next();
                text = t.name + "  ·  " + t.percent + "%";
                progress = t.percent;
            } else {
                // 排队的任务按 0% 算会拉低整体进度，汇总时只统计真正在下载的任务
                long sum = 0;
                int active = 0;
                for (Task t : tasks.values()) {
                    if (!t.waiting) { sum += t.percent; active++; }
                }
                progress = active > 0 ? (int) (sum / active) : 0;
                text = "正在下载 " + n + " 个文件"
                        + (n > active ? "（" + (n - active) + " 排队）" : "")
                        + "  ·  " + progress + "%";
            }
        }
        notificationManager.notify(NOTIFICATION_ID, notification(text, progress));
    }

    private ArrayList<Bundle> taskSnapshot() {
        ArrayList<Bundle> snap = new ArrayList<>();
        synchronized (tasks) {
            for (Map.Entry<Long, Task> e : tasks.entrySet()) {
                Bundle t = new Bundle();
                t.putLong("id", e.getKey());
                t.putString("name", e.getValue().name);
                t.putInt("percent", e.getValue().percent);
                t.putBoolean("waiting", e.getValue().waiting);
                t.putLong("speed", e.getValue().speed);
                snap.add(t);
            }
        }
        return snap;
    }

    private void sendStatus() {
        Bundle b = new Bundle();
        b.putBoolean("running", running);
        b.putString("ip", Util.getLocalIpv4());
        b.putInt("port", state.httpPort);
        b.putString("name", state.friendlyName);
        b.putString("udn", state.udn);
        b.putString("uri", state.currentUri);
        b.putString("last", lastDownload);
        b.putInt("percent", lastPercent);
        b.putParcelableArrayList("tasks", taskSnapshot());
        broadcast(ACTION_STATUS, b);
    }

    private void broadcast(String action, Bundle extras) {
        Intent i = new Intent(action).setPackage(getPackageName());
        i.putExtras(extras);
        sendBroadcast(i);
    }

    private Notification notification(String text, int progress) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("DLNA投屏下载器")
                .setContentText(text)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, flags));
        if (progress >= 0) b.setProgress(100, progress, false);
        String chip = progress >= 0 ? progress + "%"
                : text.contains("已保存") ? "已保存"
                : text.contains("失败") ? "失败" : "接收中";
        applyLiveUpdate(b, chip);
        return b.build();
    }

    /**
     * Android 16 (API 36) 起的「实时动态 / Live Updates」：符合条件的持续通知
     * 会被系统提升为状态栏胶囊（status chip）、通知栏与锁屏顶部的常驻卡片。
     * 本工程 compileSdk 35，用反射调用 36+ 的 API；低版本或不支持的设备自动降级为普通通知。
     * 必要条件（清单权限、ongoing、contentTitle、标准样式、渠道非 MIN）均已满足。
     */
    private void applyLiveUpdate(Notification.Builder b, String chip) {
        if (Build.VERSION.SDK_INT < 36) return;
        try {
            Notification.Builder.class
                    .getMethod("setRequestPromotedOngoing", boolean.class).invoke(b, true);
        } catch (Throwable t) {
            // 少数实现只认 extra；getExtras() 返回内部 Bundle 引用，不会覆盖进度字段
            try {
                b.getExtras().putBoolean("android.requestPromotedOngoing", true);
            } catch (Throwable ignored) {}
        }
        try {
            Notification.Builder.class
                    .getMethod("setShortCriticalText", String.class).invoke(b, chip);
        } catch (Throwable ignored) {}
    }
}
