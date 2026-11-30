package com.leo.cartools;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * 诊断日志：按天滚动写入应用外部私有目录，供事后 adb pull 分析。
 *
 * 目录（优先）：/sdcard/Download/CarHelperLogs/  —— 文件管理器可直接访问
 * 目录（无存储权限时退回）：/sdcard/Android/data/com.leo.cartools/files/diag/
 * 文件：diag-2026-11-30.log
 * 策略：追加写、每行 flush、保留最近 {@link #KEEP_DAYS} 天、总量超 {@link #MAX_TOTAL_BYTES} 删最旧。
 *
 * 行格式（便于 grep/awk）：
 *   HH:mm:ss.SSS S v=42.3 acc=5.0 gps=1 reason=MOVING mode=OUT req=OUT auto=0 defr=0 g=8 rc=1
 *   HH:mm:ss.SSS E SWITCH ->OUT ok=1 speed=42
 */
public final class DiagLog {

    private static final String TAG = "CarHelperDiag";
    public static final int KEEP_DAYS = 4;
    public static final long MAX_TOTAL_BYTES = 64L * 1024 * 1024;

    private static final Object LOCK = new Object();
    private static final SimpleDateFormat DAY = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private static File dir;
    private static OutputStreamWriter writer;
    private static String curDay;
    private static volatile boolean enabled = false;

    private DiagLog() {
    }

    /** 在 Service/Activity 启动时调用；权限变化后再次调用会切换目录 */
    public static void init(Context ctx) {
        File want = resolveDir(ctx);
        synchronized (LOCK) {
            if (dir != null && dir.equals(want)) return;
            close();
            dir = want;
            curDay = null;
        }
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "mkdirs failed: " + dir);
        }
        cleanup();
    }

    /** 优先公共 Download（文件管理器可见），无权限时退回应用外部私有目录 */
    private static File resolveDir(Context ctx) {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            File pub = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "CarHelperLogs");
            if (pub.exists() || pub.mkdirs()) return pub;
        }
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        return new File(base, "diag");
    }

    /** 当前是否已写到公共 Download 目录 */
    public static boolean isPublic() {
        File d = dir;
        return d != null && d.getAbsolutePath().contains("Download");
    }

    public static void setEnabled(boolean on) {
        enabled = on;
        if (!on) close();
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static File dir() {
        return dir;
    }

    /** 事件行（低频：切换、让行变化、服务启停） */
    public static void event(String msg) {
        if (!enabled) return;
        write("E " + msg);
    }

    /** 采样行（判定结果变化时，或 5 秒兜底） */
    public static void sample(String msg) {
        if (!enabled) return;
        write("S " + msg);
    }

    /** 原始 GPS 回调（每次 onLocationChanged 都记，用于核对 GPS 实际频率与延迟） */
    public static void raw(String msg) {
        if (!enabled) return;
        write("G " + msg);
    }

    private static void write(String line) {
        synchronized (LOCK) {
            try {
                String day = DAY.format(new Date());
                if (writer == null || !day.equals(curDay)) {
                    rotate(day);
                }
                if (writer == null) return;
                writer.write(TIME.format(new Date()));
                writer.write(' ');
                writer.write(line);
                writer.write('\n');
                writer.flush();
            } catch (Throwable t) {
                Log.w(TAG, "write fail", t);
                close();
            }
        }
    }

    private static void rotate(String day) {
        close();
        if (dir == null) return;
        try {
            File f = new File(dir, "diag-" + day + ".log");
            writer = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8");
            curDay = day;
        } catch (Throwable t) {
            Log.w(TAG, "rotate fail", t);
            writer = null;
        }
    }

    private static void close() {
        synchronized (LOCK) {
            if (writer != null) {
                try {
                    writer.close();
                } catch (Throwable ignored) {
                }
                writer = null;
            }
        }
    }

    /** 保留最近 KEEP_DAYS 个文件，且总量不超 MAX_TOTAL_BYTES */
    private static void cleanup() {
        if (dir == null) return;
        File[] files = dir.listFiles((d, name) -> name.startsWith("diag-") && name.endsWith(".log"));
        if (files == null || files.length == 0) return;
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified())); // 新→旧

        long total = 0;
        for (int i = 0; i < files.length; i++) {
            total += files[i].length();
            boolean tooOld = i >= KEEP_DAYS;
            boolean tooBig = total > MAX_TOTAL_BYTES;
            if (tooOld || tooBig) {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        }
    }

    /** 供面板展示：总量与文件数 */
    public static String summary() {
        if (dir == null) return "未初始化";
        File[] files = dir.listFiles((d, name) -> name.startsWith("diag-") && name.endsWith(".log"));
        if (files == null || files.length == 0) return "暂无日志";
        long total = 0;
        for (File f : files) total += f.length();
        return files.length + " 个文件 · " + (total / 1024) + " KB";
    }
}
