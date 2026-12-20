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
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    /** 下载历史最多保留的条数，超出后自动剔除最久的记录（只影响列表，不删除已下载文件）。 */
    private static final int MAX_HISTORY = 50;

    private TextView tvBadge, tvStatus, tvPercent, tvDownloadName, tvEmpty;
    private ProgressBar progressBar;
    private Button btnFolder;
    private ListView listFiles;
    private FileAdapter adapter;
    private final List<FileItem> items = new ArrayList<>();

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
                String action = i.getStringExtra("action");
                String name = i.getStringExtra("name");
                if ("done".equals(action)) {
                    // 完成时必须显式置满，否则进度条会停在最后一次 progress（常见 82%~99%）
                    progressBar.setProgress(100);
                    tvPercent.setText("100%");
                    if (name != null && !name.isEmpty()) tvDownloadName.setText(name);
                    addFile(name, i.getLongExtra("size", 0), i.getStringExtra("uri"));
                    Toast.makeText(MainActivity.this, "已保存: " + name, Toast.LENGTH_SHORT).show();
                } else if ("error".equals(action)) {
                    Toast.makeText(MainActivity.this, "下载失败: " + name, Toast.LENGTH_SHORT).show();
                } else {
                    int pct = i.getIntExtra("percent", 0);
                    tvPercent.setText(pct + "%");
                    progressBar.setProgress(pct);
                    if (name != null && !name.isEmpty()) tvDownloadName.setText(name);
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        tvBadge = findViewById(R.id.tvBadge);
        tvStatus = findViewById(R.id.tvStatus);
        tvPercent = findViewById(R.id.tvPercent);
        tvDownloadName = findViewById(R.id.tvDownloadName);
        tvEmpty = findViewById(R.id.tvEmpty);
        progressBar = findViewById(R.id.progressBar);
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
        tvStatus.setText(on ? "正在接收" : "未启动");
        if (i == null) return;
        int pct = i.getIntExtra("percent", 0);
        progressBar.setProgress(pct);
        tvPercent.setText(pct + "%");
        String last = i.getStringExtra("last");
        tvDownloadName.setText(last == null || last.isEmpty() ? "等待投屏…" : last);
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
        items.add(0, new FileItem(name, size, uri == null ? "" : uri));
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
            ((TextView) v.findViewById(R.id.ivIcon)).setText(iconOf(it.name));
            ((TextView) v.findViewById(R.id.tvName)).setText(it.name);
            ((TextView) v.findViewById(R.id.tvMeta)).setText(Util.humanSize(it.size) + "   ·   已保存到 DLNA-Downloads");
            return v;
        }
    }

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
