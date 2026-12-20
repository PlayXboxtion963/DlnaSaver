package com.example.dlnasaver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** 前台服务：持有组播锁，驱动 SSDP + UPnP HTTP/SOAP + 下载器。 */
public class DlnaReceiverService extends Service implements ReceiverState.Listener {

    private static final String CHANNEL = "dlnasaver";
    private static final int NOTIFICATION_ID = 1;
    private static final String P = "com.example.dlnasaver.";

    public static final String ACTION_START = P + "START";
    public static final String ACTION_STOP = P + "STOP";
    public static final String ACTION_STATUS = P + "STATUS";
    public static final String ACTION_DOWNLOAD = P + "DOWNLOAD";

    private static volatile boolean running = false;
    public static boolean isRunning() { return running; }

    private ReceiverState state;
    private Downloader downloader;
    private UpnpHttpServer httpServer;
    private Ssdp ssdp;
    private Thread httpThread, ssdpThread;
    private WifiManager.MulticastLock multicastLock;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notificationManager;
    private volatile String lastDownload = "";
    private volatile int lastPercent = 0;

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, DlnaReceiverService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, DlnaReceiverService.class).setAction(ACTION_STOP));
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
        state.friendlyName = "DLNA投屏下载器 (" + Build.MODEL + ")";
        downloader = new Downloader(this, state);
        httpServer = new UpnpHttpServer(state, downloader);
        ssdp = new Ssdp(state);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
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
        startForeground(NOTIFICATION_ID, notification("正在启动…", -1));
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
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        state.eventSender = null;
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
    public void onDownload(String action, String name, int percent, long size, String uri) {
        Bundle b = new Bundle();
        b.putString("action", action);
        b.putString("name", name);
        b.putInt("percent", percent);
        b.putLong("size", size);
        b.putString("uri", uri);
        broadcast(ACTION_DOWNLOAD, b);
        switch (action) {
            case "start":
            case "progress":
                lastDownload = name;
                lastPercent = percent;
                notificationManager.notify(NOTIFICATION_ID,
                        notification(name + "  ·  " + percent + "%", percent));
                break;
            case "done":
                lastPercent = 100;
                notificationManager.notify(NOTIFICATION_ID,
                        notification("已保存 " + name + " (" + Util.humanSize(size) + ")", -1));
                // 下载完成不改状态：由 AVTransport 状态机在曲目末尾自然结束并释放设备
                break;
            case "error":
                notificationManager.notify(NOTIFICATION_ID, notification("下载失败: " + name, -1));
                break;
        }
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
                .setContentIntent(PendingIntent.getActivity(this, 0, open, flags));
        if (progress >= 0) b.setProgress(100, progress, false);
        return b.build();
    }
}
