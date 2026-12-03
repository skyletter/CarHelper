package com.leo.cartools;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * 自动内外循环：根据 GPS 速度自动切换空调内外循环。
 *
 * 停车/堵车 → 内循环（防尾气）；跑起来 → 外循环（空气清新）。
 * 只改 HVAC_RECIRC_ON 一个字段，不碰温度、风量、AC、AUTO。
 *
 * 让行（暂停自动、不改变当前模式）：总开关关闭、AUTO 开、除霜开、P/R 档（N 允许）、GPS 失效。
 */
public class ClimateService extends Service {

    private static final String TAG = "CarHelper";
    private static final String CH = "climate";

    /* 属性 ID（实测确认） */
    /** 内循环：0=外循环 1=内循环 */
    private static final int PROP_RECIRC = 0x15400508;
    /** AUTO：1=关 2=开 */
    private static final int PROP_AUTO = 0x1540050A;
    /** 除霜：1=关 2=开 */
    private static final int PROP_DEFROST = 0x13400504;
    /** 档位：4=P 2=R 1=N 8=D 12=M */
    private static final int PROP_GEAR = 0x11400401;

    private static final int AREA_CLIMATE = 0x4000;
    private static final int AREA_DEFROST = 0x1;
    private static final int AREA_GLOBAL = 0x0;

    /** GPS 超过这个时间没更新，视为无效 */
    private static final long GPS_STALE_MS = 10_000L;
    /** 写入后的一小段时间内不回读覆盖内部状态，等车机生效 */
    private static final long WRITE_SETTLE_MS = 3_000L;

    private final ClimateCore core = new ClimateCore();
    /** 甲：主线程——GPS 回调/判定 tick 都在这。属性读取全在乙线程；
     *  切循环时的那一次写入留在主线程（最密 30 秒一次、几毫秒，可忽略） */
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 乙：后台线程——只负责读车机属性，写进下面的缓存字段 */
    private HandlerThread propThread;
    private Handler propHandler;

    /* 乙线程读到的车机状态缓存（volatile 共享），null=尚未读到 */
    private volatile Integer cachedAuto = null;
    private volatile Integer cachedDefrost = null;
    private volatile Integer cachedGear = null;
    private volatile Integer cachedRecirc = null;

    private LocationManager lm;
    private LocationListener locationListener;

    private float speedKmh = 0f;
    private boolean gpsValid = false;
    private long lastLocationAt = 0L;
    private volatile boolean hasPermission = false;

    private long lastWriteAt = 0L;
    private long lastDiagAt = 0L;
    private float lastDiagSpeed = -1f;
    private String lastDiagReason = "";

    /** 供界面读取 */
    private volatile String lastReason = "";
    private volatile int lastGear = -1;
    private volatile boolean lastAuto = false;
    private volatile boolean lastDefrost = false;
    private volatile long lastSwitchAt = 0L;

    public class LocalBinder extends Binder {
        public ClimateService service() {
            return ClimateService.this;
        }
    }

    private final LocalBinder binder = new LocalBinder();

    /** 甲的心跳：100ms 判定一次（纯内存运算）。兜底 GPS 丢点、确认窗到期、GPS 断连超时 */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            evaluate();
            handler.postDelayed(this, 100L);
        }
    };

    /** 乙的循环：500ms 读一次车机属性 */
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            pollProps();
            if (propHandler != null) propHandler.postDelayed(this, 500L);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "climate onCreate");

        // 恢复用户设置
        core.setEnabled(prefs().getBoolean(PREF_ENABLED, false));
        core.setThreshold(prefs().getInt(PREF_THRESHOLD, ClimateCore.DEFAULT_THRESHOLD));
        core.setHysteresis(prefs().getInt(PREF_HYST, ClimateCore.DEFAULT_HYSTERESIS));
        core.setConfirmInMs(prefs().getLong(PREF_CONFIRM, ClimateCore.DEFAULT_CONFIRM_IN_MS));
        core.setConfirmOutMs(prefs().getLong(PREF_CONFIRM_OUT, ClimateCore.DEFAULT_CONFIRM_OUT_MS));

        DiagLog.init(this);
        DiagLog.setEnabled(prefs().getBoolean(PREF_DIAG, true));
        DiagLog.event("CLIMATE_START enabled=" + core.isEnabled()
                + " th=" + core.getThreshold() + " hy=" + core.getHysteresis()
                + " in=" + core.getConfirmInMs() + " out=" + core.getConfirmOutMs());

        startForeground(2, buildNotification());

        // 乙：独立线程读属性，主线程不参与车机通信
        propThread = new HandlerThread("climate-props");
        propThread.start();
        propHandler = new Handler(propThread.getLooper());
        propHandler.post(poll);

        // 甲：主线程先立刻判一次（用已有速度/缓存），随后 100ms 心跳
        startLocation();
        evaluate();
        handler.postDelayed(tick, 100L);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        DiagLog.event("CLIMATE_STOP");
        handler.removeCallbacks(tick);
        if (propHandler != null) propHandler.removeCallbacks(poll);
        if (propThread != null) propThread.quitSafely();
        stopLocation();
        super.onDestroy();
    }

    // ---------- GPS ----------

    private void startLocation() {
        hasPermission = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!hasPermission) {
            Log.w(TAG, "no location permission, auto climate idle");
            return;
        }
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;

        locationListener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                if (loc == null) return;
                long at = SystemClock.elapsedRealtime();
                long gap = lastLocationAt == 0L ? 0L : at - lastLocationAt;
                lastLocationAt = at;
                gpsValid = true;
                speedKmh = loc.hasSpeed() ? loc.getSpeed() * 3.6f : 0f;
                int sats = 0;
                try {
                    if (loc.getExtras() != null) sats = loc.getExtras().getInt("satellites", 0);
                } catch (Throwable ignored) {
                }
                DiagLog.raw("v=" + Math.round(speedKmh * 10) / 10f
                        + " acc=" + Math.round(loc.getAccuracy() * 10) / 10f
                        + " sats=" + sats
                        + " gap=" + gap
                        + " hasSpeed=" + (loc.hasSpeed() ? 1 : 0));
                // 事件驱动：速度一到立刻判定，不等心跳
                evaluate();
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
                gpsValid = false;
            }
        };

        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, locationListener,
                    Looper.getMainLooper());
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last != null && last.hasSpeed()
                    && SystemClock.elapsedRealtime() - last.getTime() < 60_000L) {
                speedKmh = last.getSpeed() * 3.6f;
                lastLocationAt = SystemClock.elapsedRealtime();
                gpsValid = true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "requestLocationUpdates failed", t);
        }
    }

    private void stopLocation() {
        if (lm != null && locationListener != null) {
            try {
                lm.removeUpdates(locationListener);
            } catch (Throwable ignored) {
            }
        }
        locationListener = null;
    }

    // ---------- 主循环 ----------

    /**
     * 乙线程：读车机属性并缓存。所有 Binder 读取都在这里发生，
     * 主线程（甲）不参与读取，不会被车机通信卡顿拖累。
     * 读完立刻通知甲判定一次（让行状态变化第一时间生效）。
     */
    private void pollProps() {
        // 定位权限可能在服务启动后才授予（面板先起服务再弹授权框），
        // 授予后自动启动 GPS，无需重启服务
        if (!hasPermission && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED) {
            handler.post(this::startLocation);
        }

        Integer auto = CarProp.readInt(PROP_AUTO, AREA_CLIMATE);
        Integer defrost = CarProp.readInt(PROP_DEFROST, AREA_DEFROST);
        Integer gear = CarProp.readInt(PROP_GEAR, AREA_GLOBAL);
        Integer recirc = CarProp.readInt(PROP_RECIRC, AREA_CLIMATE);

        if (auto != null) {
            cachedAuto = auto;
            lastAuto = auto == 2;
        }
        if (defrost != null) {
            cachedDefrost = defrost;
            lastDefrost = defrost == 2;
        }
        if (gear != null) {
            cachedGear = gear;
            lastGear = gear;
        }
        if (recirc != null) cachedRecirc = recirc;

        // 状态刷新后立即让甲判一次：乙发现 AUTO/除霜/档位变化时，第一时间叫停
        handler.post(this::evaluate);
    }

    /**
     * 主线程：用缓存的车机状态 + 最新 GPS 速度做一次判定。
     * 由三处触发：GPS 回调（事件驱动）、100ms 心跳（兜底）、属性轮询完成后。
     *
     * 车机状态尚未读到（auto/defrost/gear 任一为 null）时直接跳过：
     * 行驶中服务被重新拉起时，getLastKnownLocation 会立刻给出有效速度，
     * 若此时按"默认 AUTO 关、档位未知"判定，可能在 AUTO/除霜模式下误切循环。
     */
    private void evaluate() {
        // 属性就绪闸门：首轮读取落地前不判定
        if (cachedAuto == null || cachedDefrost == null || cachedGear == null) {
            return;
        }

        long now = SystemClock.elapsedRealtime();

        Integer auto = cachedAuto;
        Integer defrost = cachedDefrost;
        Integer gear = cachedGear;
        Integer recirc = cachedRecirc;

        core.setAutoOn(auto != null && auto == 2);
        core.setDefrostOn(defrost != null && defrost == 2);
        core.setGear(gear == null ? -1 : gear);

        // 同步车机实际循环状态（用户手动改过时保持一致），写入后 3 秒内跳过。
        // 车机约定与 AAOS 直觉相反：0=内循环 1=外循环（实车目视确认）
        if (recirc != null && (now - lastWriteAt) > WRITE_SETTLE_MS) {
            core.seedMode(recirc == 0 ? ClimateCore.Mode.INSIDE : ClimateCore.Mode.OUTSIDE);
        }

        boolean gpsOk = gpsValid && (now - lastLocationAt) < GPS_STALE_MS;
        ClimateCore.Decision d = core.update(now, speedKmh, gpsOk);
        lastReason = reasonText(d.reason);

        // 诊断采样：速度变化 ≥0.5、判定结果变化、或 5 秒兜底时记录
        boolean diagChanged = Math.abs(speedKmh - lastDiagSpeed) >= 0.5f
                || d.shouldSwitch()
                || !d.reason.name().equals(lastDiagReason);
        if (diagChanged || now - lastDiagAt >= 5_000L) {
            lastDiagAt = now;
            lastDiagSpeed = speedKmh;
            lastDiagReason = d.reason.name();
            DiagLog.sample("v=" + Math.round(speedKmh * 10) / 10f
                    + " gps=" + (gpsOk ? 1 : 0)
                    + " reason=" + d.reason
                    + " mode=" + (core.getMode() == ClimateCore.Mode.INSIDE ? "IN" : "OUT")
                    + " req=" + (d.shouldSwitch()
                        ? (d.mode == ClimateCore.Mode.INSIDE ? "IN" : "OUT") : "-")
                    + " auto=" + (cachedAuto == null ? "?" : cachedAuto)
                    + " defr=" + (cachedDefrost == null ? "?" : cachedDefrost)
                    + " g=" + (cachedGear == null ? "?" : cachedGear)
                    + " rc=" + (cachedRecirc == null ? "?" : cachedRecirc));
        }

        if (d.shouldSwitch()) {
            // 车机约定：0=内循环 1=外循环（与 AAOS HVAC_RECIRC_ON 相反，实车确认）
            int target = d.mode == ClimateCore.Mode.INSIDE ? 0 : 1;
            boolean ok = CarProp.writeInt(PROP_RECIRC, AREA_CLIMATE, target);
            Log.i(TAG, "climate switch -> " + d.mode + " (" + d.reason + ") ok=" + ok
                    + " speed=" + Math.round(speedKmh));
            DiagLog.event("SWITCH ->" + (d.mode == ClimateCore.Mode.INSIDE ? "IN" : "OUT")
                    + " ok=" + ok + " speed=" + Math.round(speedKmh)
                    + " reason=" + d.reason);
            if (ok) {
                lastWriteAt = now;
                lastSwitchAt = now;
            }
        }
    }

    private static String reasonText(ClimateCore.Reason r) {
        switch (r) {
            case STOPPED: return "停车切内循环";
            case MOVING: return "行驶切外循环";
            case DISABLED: return "自动已关闭";
            case AUTO_ON: return "空调 AUTO 模式中";
            case DEFROST_ON: return "除霜模式中";
            case PARKED: return "P/R 档，不切换";
            case GPS_LOST: return "GPS 无信号";
            case MIN_DWELL: return "刚切换过，等待稳定";
            case IN_HYSTERESIS: return "速度处于中间区间";
            case PENDING: return "等待条件满足";
            case ALREADY: return "已处于目标状态";
            default: return "";
        }
    }

    // ---------- 供界面调用 ----------

    public boolean isEnabled() {
        return core.isEnabled();
    }

    public void setEnabled(boolean on) {
        core.setEnabled(on);
        prefs().edit().putBoolean(PREF_ENABLED, on).apply();
        Log.i(TAG, "climate enabled=" + on);
    }

    public int getThreshold() {
        return core.getThreshold();
    }

    public void setThreshold(int kmh) {
        core.setThreshold(kmh);
        prefs().edit().putInt(PREF_THRESHOLD, core.getThreshold()).apply();
    }

    public boolean isDiagEnabled() {
        return DiagLog.isEnabled();
    }

    public void setDiagEnabled(boolean on) {
        DiagLog.setEnabled(on);
        prefs().edit().putBoolean(PREF_DIAG, on).apply();
        DiagLog.event("DIAG_SET " + on);
    }

    public int getHysteresis() {
        return core.getHysteresis();
    }

    public void setHysteresis(int kmh) {
        core.setHysteresis(kmh);
        prefs().edit().putInt(PREF_HYST, core.getHysteresis()).apply();
    }

    public long getConfirmInMs() {
        return core.getConfirmInMs();
    }

    public long getConfirmOutMs() {
        return core.getConfirmOutMs();
    }

    public void setConfirmInMs(long ms) {
        core.setConfirmInMs(ms);
        prefs().edit().putLong(PREF_CONFIRM, core.getConfirmInMs()).apply();
    }

    public void setConfirmOutMs(long ms) {
        core.setConfirmOutMs(ms);
        prefs().edit().putLong(PREF_CONFIRM_OUT, core.getConfirmOutMs()).apply();
    }

    public ClimateCore.Mode getMode() {
        return core.getMode();
    }

    public float getSpeedKmh() {
        return speedKmh;
    }

    public boolean hasGps() {
        return gpsValid;
    }

    public boolean hasPermission() {
        return hasPermission;
    }

    public String getReason() {
        return lastReason;
    }

    public int getGear() {
        return lastGear;
    }

    public boolean isAutoMode() {
        return lastAuto;
    }

    public boolean isDefrostMode() {
        return lastDefrost;
    }

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences("cartools", MODE_PRIVATE);
    }

    private static final String PREF_ENABLED = "climate_enabled";
    private static final String PREF_THRESHOLD = "climate_threshold";
    private static final String PREF_HYST = "climate_hysteresis";
    private static final String PREF_DIAG = "diag_enabled";
    private static final String PREF_CONFIRM = "climate_confirm_in";
    private static final String PREF_CONFIRM_OUT = "climate_confirm_out";

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "Auto Climate",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        return new Notification.Builder(this, CH)
                .setContentTitle("车机助手")
                .setContentText("自动内外循环运行中")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setOngoing(true)
                .build();
    }
}
