package com.tomato.reader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

public class TomatoService extends Service {

    private static final String TAG = "TomatoService";
    private static final String CHANNEL_ID = "tnd";
    private static final int NOTIF_ID = 1001;
    static final String ACTION_STOP = "com.tomato.reader.action.STOP";
    private static final int PORT = 18423;
    private static final String PREFS_FILE = "tnd";
    // Must match upstream self_update::canonical_executable_name() on Android arm64.
    private static final String BINARY_NAME = "TomatoNovelDownloader-Android_arm64";

    private final Object stateLock = new Object();
    private volatile Process proc;
    private volatile boolean stopping;
    private boolean launching;
    private File binaryFile;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            requestStop();
            return START_NOT_STICKY;
        }

        stopping = false;
        startForeground(NOTIF_ID, buildNotification("正在启动…"));
        ensureStarted();
        // This is an explicit on-demand service; don't let Android resurrect it after user stop.
        return START_NOT_STICKY;
    }

    private void ensureStarted() {
        synchronized (stateLock) {
            if (stopping || launching || (proc != null && proc.isAlive())) return;
            launching = true;
        }
        new Thread(this::launchBinary, "tnd-launch").start();
    }

    private void launchBinary() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_FILE, MODE_PRIVATE);
            String bundledVersion = readAssetText("kernel_version.txt").trim();
            String lastBundledVersion = prefs.getString("bundled_kernel_version", "");

            binaryFile = new File(getFilesDir(), BINARY_NAME);
            // Refresh only when the APK contains a different upstream kernel release. Wrapper-only
            // updates must never downgrade a kernel that the upstream self-updater already replaced.
            if (!bundledVersion.equals(lastBundledVersion) || !binaryFile.isFile() || binaryFile.length() < 1024) {
                installBundledBinary(binaryFile);
                prefs.edit().putString("bundled_kernel_version", bundledVersion).apply();
                Log.i(TAG, "installed bundled kernel v" + bundledVersion);
            }
            binaryFile.setExecutable(true, false);
            if (!binaryFile.canExecute()) throw new IllegalStateException("内核文件不可执行");

            File data = new File(getFilesDir(), "data");
            if (!data.exists() && !data.mkdirs()) throw new IllegalStateException("无法创建配置目录");
            File cfg = new File(data, "config.yml");
            if (!cfg.exists()) copyAsset("config.yml", cfg);
            normalizeSavePath(cfg);

            if (isServerHealthy()) {
                updateNotification("下载器已运行 · 点击打开");
                monitorExistingServer();
                return;
            }

            ProcessBuilder pb = new ProcessBuilder(binaryFile.getAbsolutePath(), "--server", "--data-dir", data.getAbsolutePath());
            pb.directory(getFilesDir());
            pb.redirectErrorStream(true);
            pb.environment().put("TOMATO_WEB_ADDR", "127.0.0.1:" + PORT);
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());

            Process p;
            synchronized (stateLock) {
                if (stopping) return;
                p = pb.start();
                proc = p;
            }
            updateNotification("下载器运行中 · 点击打开");

            Thread logReader = new Thread(() -> drainLogs(p), "tnd-log");
            logReader.setDaemon(true);
            logReader.start();
            int code = p.waitFor();
            Log.i(TAG, "server process exited with " + code);
            synchronized (stateLock) {
                if (proc == p) proc = null;
            }

            // Upstream self-update exits the old process after spawning the newly replaced
            // canonical executable. Keep the foreground service alive while that server answers.
            if (!stopping && waitForServer(12_000)) {
                updateNotification("下载器已更新并重启 · 点击打开");
                monitorExistingServer();
            } else if (!stopping) {
                updateNotification("下载器已停止 · 点图标重新启动");
                stopSelf();
            }
        } catch (Throwable t) {
            Log.e(TAG, "launch failed", t);
            if (!stopping) updateNotification("启动失败：" + safeMessage(t));
            stopSelf();
        } finally {
            synchronized (stateLock) {
                launching = false;
            }
        }
    }

    private void drainLogs(Process p) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) Log.i(TAG, line);
        } catch (Exception e) {
            Log.d(TAG, "log reader ended", e);
        }
    }

    private boolean waitForServer(long timeoutMs) {
        long until = System.currentTimeMillis() + timeoutMs;
        while (!stopping && System.currentTimeMillis() < until) {
            if (isServerHealthy()) return true;
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    private void monitorExistingServer() {
        int failed = 0;
        while (!stopping) {
            if (isServerHealthy()) failed = 0;
            else if (++failed >= 6) break;
            try { Thread.sleep(2_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        if (!stopping) {
            updateNotification("下载器已停止 · 点图标重新启动");
            stopSelf();
        }
    }

    private boolean isServerHealthy() {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + PORT + "/api/status").openConnection();
            c.setConnectTimeout(700);
            c.setReadTimeout(700);
            return c.getResponseCode() == 200;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private String safeMessage(Throwable t) {
        String m = t.getMessage();
        return m == null || m.trim().isEmpty() ? t.getClass().getSimpleName() : m;
    }

    private void requestStop() {
        synchronized (stateLock) {
            if (stopping) return;
            stopping = true;
        }
        new Thread(() -> {
            Process p;
            synchronized (stateLock) {
                p = proc;
                proc = null;
            }
            if (p != null) {
                try { p.destroy(); } catch (Exception ignored) { }
                try { p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            killCanonicalProcesses();
            stopForeground(true);
            stopSelf();
        }, "tnd-stop").start();
    }

    /** Kill self-updater's detached replacement process, if it has outlived the original child. */
    private void killCanonicalProcesses() {
        if (binaryFile == null) binaryFile = new File(getFilesDir(), BINARY_NAME);
        List<Integer> matches = new ArrayList<>();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        String expected = binaryFile.getAbsolutePath();
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.matches("[0-9]+")) continue;
            try (FileInputStream in = new FileInputStream(new File(entry, "cmdline"))) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[512];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                byte[] cmdline = out.toByteArray();
                int end = 0;
                while (end < cmdline.length && cmdline[end] != 0) end++;
                String argv0 = new String(cmdline, 0, end, "UTF-8");
                if (expected.equals(argv0)) matches.add(Integer.parseInt(name));
            } catch (Exception ignored) { }
        }
        for (int pid : matches) {
            try { Os.kill(pid, OsConstants.SIGTERM); } catch (Exception ignored) { }
        }
        if (!matches.isEmpty()) {
            try { Thread.sleep(400); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            for (int pid : matches) {
                try { Os.kill(pid, OsConstants.SIGKILL); } catch (Exception ignored) { }
            }
        }
    }

    private String readAssetText(String name) throws Exception {
        try (InputStream in = getAssets().open(name); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), "UTF-8");
        }
    }

    private void installBundledBinary(File dst) throws Exception {
        File tmp = new File(dst.getParentFile(), dst.getName() + ".apk-new");
        File backup = new File(dst.getParentFile(), dst.getName() + ".apk-old");
        if (tmp.exists()) tmp.delete();
        if (backup.exists()) backup.delete();
        copyAsset("tnd", tmp);
        tmp.setExecutable(true, false);
        boolean hadOld = dst.exists();
        if (hadOld && !dst.renameTo(backup)) throw new IllegalStateException("无法备份旧内核");
        if (!tmp.renameTo(dst)) {
            if (hadOld) backup.renameTo(dst);
            throw new IllegalStateException("无法安装内核文件");
        }
        if (backup.exists()) backup.delete();
    }

    /** Old configs used an empty save_path, which would make downloads invisible to other apps. */
    private void normalizeSavePath(File cfg) {
        try {
            String txt = readAll(cfg);
            String want = pickSaveDir();
            String patched = txt
                    .replaceAll("(?m)^save_path:\\s*''\\s*$", "save_path: " + want)
                    .replaceAll("(?m)^save_path:\\s*\"\"\\s*$", "save_path: " + want);
            if (!patched.equals(txt)) writeAll(cfg, patched);
        } catch (Exception e) {
            Log.w(TAG, "normalize config failed", e);
        }
    }

    private String pickSaveDir() {
        File dir = new File("/sdcard/Download/TomatoNovel");
        try {
            if (!dir.exists()) dir.mkdirs();
            if (dir.isDirectory() && dir.canWrite()) return dir.getAbsolutePath();
        } catch (Exception ignored) { }
        File fb = new File(getFilesDir(), "books");
        fb.mkdirs();
        return fb.getAbsolutePath();
    }

    private String readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        }
    }

    private void writeAll(File f, String content) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes("UTF-8"));
            out.getFD().sync();
        }
    }

    private void copyAsset(String name, File dst) throws Exception {
        try (InputStream in = getAssets().open(name); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.getFD().sync();
        }
    }

    private void shutdown() {
        stopping = true;
        Process p = proc;
        proc = null;
        if (p != null) {
            try { p.destroy(); } catch (Exception ignored) { }
        }
        killCanonicalProcesses();
        stopForeground(true);
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "番茄下载器", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String text) {
        ensureChannel();
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open, flags);
        Intent stop = new Intent(this, TomatoService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        return b.setContentTitle("番茄小说下载器").setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download).setOngoing(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi).build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }
}
