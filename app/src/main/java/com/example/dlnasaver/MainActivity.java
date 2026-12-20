package com.example.dlnasaver;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    /** 下载历史最多保留的条数，超出后自动剔除最久的记录（只影响列表，不删除已下载文件）。 */
    private static final int MAX_HISTORY = 50;

    private TextView tvBadge, tvTaskTitle, tvTaskCount, tvTaskEmpty, tvEmpty;
    private LinearLayout taskContainer;
    private Button btnFolder;
    private ListView listFiles;
    private FileAdapter adapter;
    /** 按任务 id 分行显示进度；LinkedHashMap 保持任务出现顺序稳定，不再互相覆盖。 */
    private final LinkedHashMap<Long, TaskRow> activeTasks = new LinkedHashMap<>();
    private boolean statusRestored = false;
    private final List<FileItem> items = new ArrayList<>();
    /** 从文件内嵌标签读出的歌手/专辑/封面，以文件 URI 为键（重名文件互不干扰），仅主线程读写。 */
    private final Map<String, TrackInfo> trackInfo = new HashMap<>();
    private final Set<String> loading = new HashSet<>();
    private final ExecutorService infoPool = Executors.newFixedThreadPool(2);

    private static class TrackInfo {
        final String artist, album;
        final Bitmap cover;
        TrackInfo(String artist, String album, Bitmap cover) {
            this.artist = artist; this.album = album; this.cover = cover;
        }
    }

    private static class TaskRow {
        final View view;
        String name;
        int percent;
        boolean waiting;
        TaskRow(View view) { this.view = view; name = ""; percent = 0; waiting = false; }
    }

    private static class FileItem {
        String name, uri;
        long size;
        FileItem(String name, long size, String uri) {
            this.name = name; this.size = size; this.uri = uri;
        }
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (a == null) return;
            if (DlnaReceiverService.ACTION_STATUS.equals(a)) {
                applyStatus(i);
            } else if (DlnaReceiverService.ACTION_DOWNLOAD.equals(a)) {
                // id 把每个任务绑定到自己的那一行，多个文件同时下载时进度互不干扰
                long id = i.getLongExtra("id", -1);
                if (id < 0) id = ((long) nameKeyOf(i.getStringExtra("name")).hashCode()) & 0x7fffffffL;
                String action = i.getStringExtra("action");
                String name = i.getStringExtra("name");
                if ("done".equals(action)) {
                    // 完成时必须显式置满，否则进度条会停在最后一次 progress（常见 82%~99%）
                    upsertTask(id, name, 100, false);
                    removeTask(id);
                    addFile(name, i.getLongExtra("size", 0), i.getStringExtra("uri"));
                    Toast.makeText(MainActivity.this, "已保存: " + name, Toast.LENGTH_SHORT).show();
                } else if ("error".equals(action)) {
                    removeTask(id);
                    Toast.makeText(MainActivity.this, "下载失败: " + name, Toast.LENGTH_SHORT).show();
                } else if ("queued".equals(action)) {
                    // 排队中的任务也占一行，显示「排队中」，不占用别人的进度条
                    upsertTask(id, name, 0, true);
                } else {
                    upsertTask(id, name, i.getIntExtra("percent", 0), false);
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        setupStatusBar();
        tvBadge = findViewById(R.id.tvBadge);
        tvTaskTitle = findViewById(R.id.tvTaskTitle);
        tvTaskCount = findViewById(R.id.tvTaskCount);
        tvTaskEmpty = findViewById(R.id.tvTaskEmpty);
        tvEmpty = findViewById(R.id.tvEmpty);
        taskContainer = findViewById(R.id.taskContainer);
        btnFolder = findViewById(R.id.btnFolder);
        listFiles = findViewById(R.id.listFiles);

        adapter = new FileAdapter();
        listFiles.setAdapter(adapter);
        listFiles.setEmptyView(tvEmpty);
        listFiles.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < items.size() && !items.get(pos).uri.isEmpty()) {
                try {
                    Intent v = new Intent(Intent.ACTION_VIEW);
                    v.setDataAndType(Uri.parse(items.get(pos).uri), "*/*");
                    v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(v, "打开已下载文件"));
                } catch (Exception e) {
                    Toast.makeText(this, "无法打开: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            }
        });

        btnFolder.setOnClickListener(v -> openDownloadFolder());

        IntentFilter f = new IntentFilter();
        f.addAction(DlnaReceiverService.ACTION_STATUS);
        f.addAction(DlnaReceiverService.ACTION_DOWNLOAD);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver, f);

        loadExisting();
        updateTaskHeader();
        applyStatus(null);
        // APP 一打开即自动开始接收，无需用户手动点任何按钮
        if (!DlnaReceiverService.isRunning()) {
            askNotificationPermission();
            askStoragePermission();
            DlnaReceiverService.start(this);
        }
    }

    private void applyStatus(Intent i) {
        boolean on = i != null ? i.getBooleanExtra("running", false) : DlnaReceiverService.isRunning();
        tvBadge.setText(on ? "●  运行中" : "○  未启动");
        if (i == null || statusRestored || !activeTasks.isEmpty()) return;
        // Activity 重建时从服务的状态快照恢复正在下载的任务；之后靠各自的进度广播增量更新
        ArrayList<Bundle> snap = i.getParcelableArrayListExtra("tasks");
        if (snap != null && !snap.isEmpty()) {
            restoreTasks(snap);
            statusRestored = true;
        }
    }

    private static String nameKeyOf(String s) { return s == null ? "" : s; }

    /** 新增或刷新某一行，只更新该任务的文本与进度条。 */
    private void upsertTask(long id, String name, int pct, boolean waiting) {
        TaskRow r = activeTasks.get(id);
        if (r == null) {
            View v = LayoutInflater.from(this).inflate(R.layout.item_task, taskContainer, false);
            r = new TaskRow(v);
            activeTasks.put(id, r);
            taskContainer.addView(v);
        }
        if (name != null && !name.isEmpty()) r.name = name;
        r.percent = pct;
        r.waiting = waiting;
        ((TextView) r.view.findViewById(R.id.tvTaskName))
                .setText(r.name.isEmpty() ? "媒体" : r.name);
        ((TextView) r.view.findViewById(R.id.tvTaskPercent))
                .setText(waiting ? "排队中" : pct + "%");
        ((ProgressBar) r.view.findViewById(R.id.taskProgress)).setProgress(waiting ? 0 : pct);
        updateTaskHeader();
    }

    private void removeTask(long id) {
        TaskRow r = activeTasks.remove(id);
        if (r != null) taskContainer.removeView(r.view);
        updateTaskHeader();
    }

    private void restoreTasks(ArrayList<Bundle> snap) {
        for (TaskRow r : activeTasks.values()) taskContainer.removeView(r.view);
        activeTasks.clear();
        for (Bundle t : snap) {
            upsertTask(t.getLong("id"), t.getString("name"), t.getInt("percent"),
                    t.getBoolean("waiting", false));
        }
        updateTaskHeader();
    }

    private void updateTaskHeader() {
        int n = activeTasks.size();
        tvTaskTitle.setText(n > 1 ? "正在下载 (" + n + ")" : "正在下载");
        tvTaskCount.setText(n > 0 ? n + " 个任务" : "");
        tvTaskEmpty.setVisibility(n == 0 ? View.VISIBLE : View.GONE);
    }

    /** 状态栏透明、渐变延伸到底；顶部间距用系统 inset，自动适配不同状态栏高度与刘海。 */
    private void setupStatusBar() {
        // 部分 OEM（如 MIUI）会自行给状态栏染色，代码里再置一次确保渐变能透上来
        getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        final View header = findViewById(R.id.header);
        final int baseTop = header.getPaddingTop();
        header.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            if (top <= 0) {
                int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) top = getResources().getDimensionPixelSize(id);
            }
            v.setPadding(v.getPaddingLeft(), baseTop + top,
                    v.getPaddingRight(), v.getPaddingBottom());
            return insets;
        });
        header.requestApplyInsets();
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
        }
    }

    /** Android 9 及以下走文件直写分支，必须动态申请外部存储权限；Android 10+ 用 MediaStore 无需此权限。 */
    private void askStoragePermission() {
        if (Build.VERSION.SDK_INT >= 29) return;
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1002);
        }
    }

    /** 打开 Download/DLNA-Downloads 文件夹；不支持目录 URI 时退回系统下载列表。 */
    private void openDownloadFolder() {
        // Android 9 的 DocumentsUI 会对 document/ 形式 URI 调 getRootId 并抛 IllegalArgumentException，
        // 所以只在 Android 10+ 使用该方式，低版本直接退回系统下载列表。
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW);
                Uri u = Uri.parse("content://com.android.externalstorage.documents/document/"
                        + "primary%3A" + Environment.DIRECTORY_DOWNLOADS + "%2FDLNA-Downloads");
                i.setDataAndType(u, DocumentsContract.Document.MIME_TYPE_DIR);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Exception ignored) {}
        }
        try {
            startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        } catch (Exception ignored) {}
        Toast.makeText(this, "请在文件管理器中查看 Download/DLNA-Downloads", Toast.LENGTH_LONG).show();
    }

    private void addFile(String name, long size, String uri) {
        if (name == null) return;
        String u = uri == null ? "" : uri;
        // 新文件已完成写标签，强制重新读一次，避免命中同名旧文件的「无封面」缓存
        trackInfo.remove(u);
        loading.remove(u);
        items.add(0, new FileItem(name, size, u));
        trimHistory();
    }

    /** items 按「新 → 旧」排列，尾部即最久的记录；保留最新 MAX_HISTORY 条。 */
    private void trimHistory() {
        while (items.size() > MAX_HISTORY) items.remove(items.size() - 1);
        adapter.notifyDataSetChanged();
    }

    private static String iconOf(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".flac")
                || n.endsWith(".aac") || n.endsWith(".wav") || n.endsWith(".ogg")) return "♪";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")) return "▣";
        if (n.matches(".*\\.(mp4|mkv|avi|ts|m4v)$")) return "▶";
        return "▤";
    }

    private class FileAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int p) { return items.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int p, View v, ViewGroup parent) {
            if (v == null) v = LayoutInflater.from(MainActivity.this)
                    .inflate(R.layout.item_file, parent, false);
            FileItem it = items.get(p);
            ImageView cover = v.findViewById(R.id.ivCover);
            TextView icon = v.findViewById(R.id.ivIcon);
            TrackInfo ti = trackInfo.get(it.uri);
            if (ti != null && ti.cover != null) {
                cover.setImageBitmap(ti.cover);
                icon.setVisibility(View.GONE);
            } else {
                cover.setImageBitmap(null);
                icon.setVisibility(View.VISIBLE);
                icon.setText(iconOf(it.name));
            }
            ((TextView) v.findViewById(R.id.tvName)).setText(it.name);
            String meta = Util.humanSize(it.size);
            if (ti != null) {
                String line = !ti.artist.isEmpty() && !ti.album.isEmpty()
                        ? ti.artist + " - " + ti.album
                        : (!ti.artist.isEmpty() ? ti.artist : ti.album);
                if (!line.isEmpty()) meta += "   ·   " + line;
            }
            ((TextView) v.findViewById(R.id.tvMeta)).setText(meta);
            if (ti == null && !it.uri.isEmpty() && !loading.contains(it.uri)) {
                loading.add(it.uri);
                loadInfo(it.uri);
            }
            return v;
        }
    }

    /** 后台读取文件内嵌标签（歌手/专辑/封面），完成后回主线程刷新列表。 */
    private void loadInfo(final String uri) {
        infoPool.execute(() -> {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            String artist = "", album = "";
            Bitmap cover = null;
            try {
                r.setDataSource(MainActivity.this, Uri.parse(uri));
                artist = nz(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
                album = nz(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
                byte[] pic = r.getEmbeddedPicture();
                if (pic != null) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
                    int s = 1;
                    while (o.outWidth > 0 && o.outHeight > 0
                            && (o.outWidth / s > 160 || o.outHeight / s > 160)) s *= 2;
                    o.inJustDecodeBounds = false;
                    o.inSampleSize = s;
                    cover = BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
                }
            } catch (Exception ignored) {
            } finally {
                try { r.release(); } catch (Exception ignored) {}
            }
            if ("<unknown>".equalsIgnoreCase(artist) || "unknown".equalsIgnoreCase(artist)) artist = "";
            if ("<unknown>".equalsIgnoreCase(album) || "unknown".equalsIgnoreCase(album)) album = "";
            final String a = artist, b = album;
            final Bitmap c = cover;
            runOnUiThread(() -> {
                trackInfo.put(uri, new TrackInfo(a, b, c));
                adapter.notifyDataSetChanged();
            });
        });
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }

    private void loadExisting() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Cursor c = getContentResolver().query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME,
                                MediaStore.Downloads.SIZE, MediaStore.Downloads.RELATIVE_PATH},
                        MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                        new String[]{Environment.DIRECTORY_DOWNLOADS + "/DLNA-Downloads%"},
                        MediaStore.Downloads.DATE_ADDED + " DESC");
                if (c != null) {
                    while (c.moveToNext()) {
                        String u = MediaStore.Downloads.EXTERNAL_CONTENT_URI.buildUpon()
                                .appendPath(c.getString(0)).build().toString();
                        items.add(new FileItem(c.getString(1), c.getLong(2), u));
                    }
                    c.close();
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), "DLNA-Downloads");
                File[] fs = dir.listFiles();
                if (fs != null) {
                    Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                    for (File f : fs) items.add(new FileItem(f.getName(), f.length(), Uri.fromFile(f).toString()));
                }
            }
        } catch (Exception ignored) {}
        // 冷启动从磁盘/MediaStore 恢复历史时同样套用 50 条上限
        trimHistory();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(receiver); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
