package com.atvremote.pair;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Set;

/**
 * 遥控器守护：开机 / 唤醒后自动把已配对的蓝牙遥控器重新挂上 HID。
 *
 * 触发源（本机实测）：
 *   android.intent.action.SCREEN_ON   —— 唤醒 4ms 后就会发，最可靠
 *   BluetoothAdapter.ACTION_STATE_CHANGED —— 蓝牙重新打开
 *   HID 连接状态变化 —— 掉线当场记录原因
 *
 * 判定与修复沿用 2.2 的思路：
 *   profile state=2 不算连上，必须在内核 InputDevice 里看到同名节点才算按键可用；
 *   假连接（state=2 但没节点）要先 disconnect，等状态回落再 connect。
 */
public class GuardService extends Service {

    static final String TAG = "BTPairGuard";

    static final String PREF = "btpair";
    static final String K_LAST_MAC = "lastMac";
    static final String K_MUTED = "guardMuted";
    static final String K_KEYWORD = "guardKeyword";
    static final String DEFAULT_KEYWORD = "遥控器";

    static final String ACTION_HID_STATE = "android.bluetooth.hid.profile.action.CONNECTION_STATE_CHANGED";
    static final int PROFILE_HID_HOST = 4;
    static final String CHANNEL_ID = "guard";
    static final int NOTIF_ID = 0x7B01;

    /** 每次唤醒最多试 5 次，间隔递增；遥控器是周期性广播可连的，通常第 1 次就中。 */
    private static final long[] BACKOFF = {0L, 1500L, 4000L, 9000L, 15000L};

    /**
     * 主动巡检间隔。这台电视的蓝牙栈实测不发 hid.profile.CONNECTION_STATE_CHANGED
     * （广播历史里 50+ 条记录、跨 2 分钟，一条 HID 都没有），所以掉线只能靠自己轮询发现。
     */
    private static final long POLL_MS = 6000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private BluetoothAdapter adapter;
    private BluetoothProfile hid;
    private boolean proxyRequested;

    private boolean working;
    private int attempt;
    private long lastKickAt;
    private String lastDropNote = "";
    private boolean registered;
    /** 上一轮巡检时按键通道是否正常，用于只在「正常 → 异常」这一跳记录 DROP。 */
    private Boolean lastPresent;
    private long lastPresentAt;
    private long lastSkipLogAt;

    private final SimpleDateFormat ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    public static void start(Context c) {
        try {
            Intent i = new Intent(c, GuardService.class);
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
        } catch (Throwable t) {
            Log.w(TAG, "start failed: " + t);
        }
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    public void onCreate() {
        super.onCreate();
        bypassHiddenApi();
        channel();
        try {
            startForeground(NOTIF_ID, buildNotification());
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed: " + t);
        }
        adapter = BluetoothAdapter.getDefaultAdapter();

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_BOOT_COMPLETED);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(ACTION_HID_STATE);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        try {
            registerReceiver(rcv, f);
            registered = true;
        } catch (Throwable t) {
            Log.w(TAG, "registerReceiver failed: " + t);
        }

        log("service up, pid=" + android.os.Process.myPid());
        main.postDelayed(new Runnable() {
            public void run() {
                kick("startup");
            }
        }, 4000);
        main.postDelayed(poll, 5000);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(NOTIF_ID, buildNotification());
        } catch (Throwable ignored) {
        }
        if (intent != null && intent.getBooleanExtra("kick", false)) {
            kick("intent");
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (registered) {
            try {
                unregisterReceiver(rcv);
            } catch (Throwable ignored) {
            }
            registered = false;
        }
        main.removeCallbacksAndMessages(null);
        log("service down");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ 事件

    private final BroadcastReceiver rcv = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent it) {
            String a = it == null ? null : it.getAction();
            if (a == null) {
                return;
            }
            if (Intent.ACTION_SCREEN_ON.equals(a)) {
                log("EVENT screen_on");
                main.postDelayed(new Runnable() {
                    public void run() {
                        kick("screen_on");
                    }
                }, 800);
                return;
            }
            if (Intent.ACTION_BOOT_COMPLETED.equals(a)) {
                log("EVENT boot_completed");
                kick("boot");
                return;
            }
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(a)) {
                int st = it.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                log("EVENT bt_state=" + st);
                if (st == BluetoothAdapter.STATE_ON) {
                    kick("bt_on");
                }
                return;
            }
            if (ACTION_HID_STATE.equals(a)) {
                BluetoothDevice d = it.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int st = it.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                log("EVENT hid_state=" + st + " dev=" + (d == null ? "-" : d.getAddress()) + extras(it));
                if (st == BluetoothProfile.STATE_DISCONNECTED) {
                    noteDrop(d, it);
                } else if (st == BluetoothProfile.STATE_CONNECTED) {
                    main.postDelayed(new Runnable() {
                        public void run() {
                            if (working) {
                                return;
                            }
                            kick("hid_connected_check");
                        }
                    }, 2500);
                }
                return;
            }
            if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(a)) {
                BluetoothDevice d = it.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                log("EVENT acl_down " + (d == null ? "-" : d.getAddress()) + extras(it));
                return;
            }
        }
    };

    private String extras(Intent it) {
        Bundle b = it.getExtras();
        if (b == null || b.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" extras{");
        Set<String> ks = b.keySet();
        boolean first = true;
        for (String k : ks) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(k).append('=').append(String.valueOf(b.get(k)));
        }
        return sb.append('}').toString();
    }

    /** 掉线当场把上下文写进日志：这是下次排查的唯一线索（logcat 只有 1MB，几小时就滚没了）。 */
    private void noteDrop(BluetoothDevice d, Intent it) {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean inter = pm != null && pm.isInteractive();
        boolean enabled = adapter != null && adapter.isEnabled();
        boolean node = d != null && inputPresent(d);
        lastDropNote = "interactive=" + inter + " btOn=" + enabled + " inputNode=" + node;
        log("DROP " + (d == null ? "-" : d.getAddress()) + " " + lastDropNote + extras(it));
    }

    // ------------------------------------------------------------ 重连主流程

    /** 主动巡检：广播靠不住（本机实测不发 HID 状态），所以自己看输入节点还在不在。 */
    private final Runnable poll = new Runnable() {
        public void run() {
            try {
                watch();
            } catch (Throwable t) {
                log("poll error: " + t);
            }
            main.postDelayed(this, POLL_MS);
        }
    };

    private void watch() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) {
            return;   // 待机期间不判断、不记 DROP；唤醒时 SCREEN_ON 会重新拉起
        }
        if (adapter == null) {
            adapter = BluetoothAdapter.getDefaultAdapter();
        }
        if (adapter == null || !adapter.isEnabled()) {
            return;
        }
        BluetoothDevice d = pick();
        if (d == null) {
            return;
        }
        boolean present = inputPresent(d);
        if (present) {
            if (Boolean.FALSE.equals(lastPresent)) {
                log("RECOVERED input node back " + d.getAddress() + " gap="
                        + (lastPresentAt > 0 ? ((SystemClock.uptimeMillis() - lastPresentAt) / 1000) + "s" : "-"));
            }
            lastPresent = Boolean.TRUE;
            lastPresentAt = SystemClock.uptimeMillis();
            return;
        }
        if (lastPresent == null || lastPresent) {
            ensureProxy();
            int st = hidState(d);
            lastDropNote = "hidState=" + st + " btOn=" + adapter.isEnabled() + " interactive=true";
            log("DROP " + d.getAddress() + " " + lastDropNote + " lastOkAgo="
                    + (lastPresentAt == 0 ? "-" : ((SystemClock.uptimeMillis() - lastPresentAt) / 1000) + "s"));
        }
        lastPresent = Boolean.FALSE;
        kick("poll_missing");
    }

    private void kick(String why) {
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        if (sp.getBoolean(K_MUTED, false)) {
            // 用户手动断开期间巡检会一直命中，日志按分钟节流，别刷屏
            if (SystemClock.uptimeMillis() - lastSkipLogAt > 60000) {
                lastSkipLogAt = SystemClock.uptimeMillis();
                log("skip(" + why + "): guard muted by user, remote stays off");
            }
            lastPresent = Boolean.FALSE;
            return;
        }
        if (working) {
            return;
        }
        if (SystemClock.uptimeMillis() - lastKickAt < 3000) {
            return;
        }
        lastKickAt = SystemClock.uptimeMillis();
        working = true;
        attempt = 0;
        log("KICK(" + why + ")");
        main.postDelayed(tick, 300);
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            try {
                step();
            } catch (Throwable t) {
                log("step error: " + t);
                finish("error");
            }
        }
    };

    private void step() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isInteractive()) {
            finish("not interactive");
            return;
        }
        if (adapter == null) {
            adapter = BluetoothAdapter.getDefaultAdapter();
        }
        if (adapter == null || !adapter.isEnabled()) {
            finish("bt off");
            return;
        }
        BluetoothDevice d = pick();
        if (d == null) {
            finish("no bonded remote");
            return;
        }
        if (inputPresent(d)) {
            log("OK input node present " + d.getAddress());
            finish("already ok");
            return;
        }
        if (attempt >= BACKOFF.length) {
            finish("give up after " + attempt);
            return;
        }
        long delay = BACKOFF[attempt];
        attempt++;
        main.postDelayed(new Runnable() {
            public void run() {
                oneShot();
            }
        }, delay);
    }

    private void oneShot() {
        BluetoothDevice d = pick();
        if (d == null) {
            finish("device gone");
            return;
        }
        if (inputPresent(d)) {
            log("OK input node present " + d.getAddress());
            finish("already ok");
            return;
        }
        ensureProxy();
        int st = hidState(d);
        log("try#" + attempt + " state=" + st + " " + d.getAddress());
        if (st == BluetoothProfile.STATE_CONNECTED) {
            // 假连接：通道在但按键不生效，先断开，给栈时间回落，再重挂
            log("repair: state=2 without input node -> disconnect first");
            hidDisconnect(d);
            main.postDelayed(new Runnable() {
                public void run() {
                    BluetoothDevice dd = pick();
                    if (dd == null) {
                        finish("device gone");
                        return;
                    }
                    hidSetPriority(dd, 100);
                    hidConnect(dd);
                    step();
                }
            }, 2000);
            return;
        }
        if (st == BluetoothProfile.STATE_DISCONNECTING) {
            step();
            return;
        }
        hidSetPriority(d, 100);
        boolean ok = hidConnect(d);
        log("connect sent=" + ok);
        step();
    }

    private void finish(String why) {
        working = false;
        attempt = 0;
        log("done(" + why + ")");
    }

    // ------------------------------------------------------------ HID / 设备

    private void ensureProxy() {
        if (hid != null || proxyRequested || adapter == null) {
            return;
        }
        proxyRequested = true;
        try {
            adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    hid = proxy;
                    proxyRequested = false;
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    hid = null;
                    proxyRequested = false;
                }
            }, PROFILE_HID_HOST);
        } catch (Throwable t) {
            proxyRequested = false;
            log("getProfileProxy failed: " + t);
        }
    }

    private int hidState(BluetoothDevice d) {
        if (hid == null || d == null) {
            return -1;
        }
        try {
            Method m = hid.getClass().getMethod("getConnectionState", BluetoothDevice.class);
            return (Integer) m.invoke(hid, d);
        } catch (Throwable t) {
            return -1;
        }
    }

    private boolean hidConnect(BluetoothDevice d) {
        if (hid == null || d == null) {
            return false;
        }
        try {
            Method m = hid.getClass().getMethod("connect", BluetoothDevice.class);
            return (Boolean) m.invoke(hid, d);
        } catch (Throwable t) {
            log("hidConnect failed: " + t);
            return false;
        }
    }

    private boolean hidDisconnect(BluetoothDevice d) {
        if (hid == null || d == null) {
            return false;
        }
        try {
            Method m = hid.getClass().getMethod("disconnect", BluetoothDevice.class);
            return (Boolean) m.invoke(hid, d);
        } catch (Throwable t) {
            log("hidDisconnect failed: " + t);
            return false;
        }
    }

    private boolean hidSetPriority(BluetoothDevice d, int value) {
        if (hid == null || d == null) {
            return false;
        }
        try {
            Method m = hid.getClass().getMethod("setPriority", BluetoothDevice.class, int.class);
            return (Boolean) m.invoke(hid, d, value);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 优先用上次在界面里选中的那台，其次按名字关键字找已配对设备。 */
    private BluetoothDevice pick() {
        if (adapter == null || !adapter.isEnabled()) {
            return null;
        }
        SharedPreferences sp = getSharedPreferences(PREF, MODE_PRIVATE);
        String mac = sp.getString(K_LAST_MAC, null);
        if (mac != null && mac.length() > 5) {
            try {
                BluetoothDevice d = adapter.getRemoteDevice(mac);
                if (d != null && d.getBondState() == BluetoothDevice.BOND_BONDED) {
                    return d;
                }
            } catch (Throwable ignored) {
            }
        }
        String kw = sp.getString(K_KEYWORD, DEFAULT_KEYWORD);
        try {
            Set<BluetoothDevice> set = adapter.getBondedDevices();
            if (set == null) {
                return null;
            }
            BluetoothDevice best = null;
            for (BluetoothDevice d : set) {
                String n = null;
                try {
                    n = d.getName();
                } catch (Throwable ignored) {
                }
                if (n == null) {
                    continue;
                }
                if (kw == null || kw.trim().isEmpty() || n.contains(kw.trim())) {
                    if (best == null) {
                        best = d;
                    }
                }
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 真正的「按键能不能用」判据：内核输入设备里有没有同名节点。 */
    private boolean inputPresent(BluetoothDevice d) {
        if (d == null) {
            return false;
        }
        String dn = null;
        try {
            dn = d.getName();
        } catch (Throwable ignored) {
        }
        if (dn != null) {
            dn = dn.trim();
        }
        String addr = null;
        try {
            addr = d.getAddress();
        } catch (Throwable ignored) {
        }
        String addrUs = addr == null ? null : addr.replace(':', '_');
        try {
            for (int id : InputDevice.getDeviceIds()) {
                InputDevice in = InputDevice.getDevice(id);
                if (in == null) {
                    continue;
                }
                String n = in.getName();
                if (n == null || n.trim().isEmpty()) {
                    continue;
                }
                if (dn != null && !dn.isEmpty() && n.trim().equalsIgnoreCase(dn)) {
                    return true;
                }
                if (addr != null && (n.trim().equalsIgnoreCase(addr)
                        || (addrUs != null && n.trim().equalsIgnoreCase(addrUs)))) {
                    return true;
                }
            }
        } catch (Throwable t) {
            log("inputPresent failed: " + t);
        }
        return false;
    }

    // ------------------------------------------------------------ 通知 / 日志

    private void channel() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "遥控器守护",
                    NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        } catch (Throwable t) {
            Log.w(TAG, "channel failed: " + t);
        }
    }

    private Notification buildNotification() {
        Notification.Builder b;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("遥控器守护已开启")
                .setContentText("开机 / 唤醒后自动回连已配对的遥控器")
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_MIN);
        return b.build();
    }

    /** 落盘到应用私有外部目录，adb pull 可取；logcat 只有 1MB，几小时就滚没了。 */
    private void log(String s) {
        String line = ts.format(new Date()) + " " + s;
        Log.i(TAG, s);
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) {
                dir = getFilesDir();
            }
            File f = new File(dir, "btpair-guard.log");
            if (f.exists() && f.length() > 256 * 1024) {
                File old = new File(dir, "btpair-guard.old.log");
                if (old.exists()) {
                    old.delete();
                }
                f.renameTo(old);
            }
            FileWriter w = new FileWriter(f, true);
            try {
                w.write(line);
                w.write('\n');
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 服务可能在 MainActivity 从没启动过的情况下先起来（开机），隐藏 API 豁免得自己再做一遍。 */
    private void bypassHiddenApi() {
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod(
                    "getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntime = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(vmRuntime, "getRuntime", null);
            Object runtime = getRuntime.invoke(null);
            Method setExemptions = (Method) getDeclaredMethod.invoke(
                    vmRuntime, "setHiddenApiExemptions", new Class[]{String[].class});
            setExemptions.invoke(runtime, (Object) new String[]{"L"});
        } catch (Throwable t) {
            Log.w(TAG, "hiddenApi exemption failed: " + t);
        }
    }
}
