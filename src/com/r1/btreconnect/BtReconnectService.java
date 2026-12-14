package com.r1.btreconnect;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcelable;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class BtReconnectService extends Service {
    public static final String TAG = "R1BtReconnect";

    public static final String EXTRA_FROM_BOOT = "from_boot";
    public static final String EXTRA_TRIGGER_ACTION = "trigger_action";

    public static final String ACTION_UI_UPDATE = "com.r1.btreconnect.UI_UPDATE";
    public static final String ACTION_CONNECT_NOW = "com.r1.btreconnect.CONNECT_NOW";
    public static final String ACTION_ENTER_BT_MODE = "com.r1.btreconnect.ENTER_BT_MODE";
    public static final String ACTION_SET_TARGET = "com.r1.btreconnect.SET_TARGET";
    public static final String ACTION_TOGGLE_AUTO = "com.r1.btreconnect.TOGGLE_AUTO";
    public static final String ACTION_TOGGLE_KEEP_ON = "com.r1.btreconnect.TOGGLE_KEEP_ON";
    public static final String ACTION_DUMP_STATUS = "com.r1.btreconnect.DUMP_STATUS";
    public static final String ACTION_RETRY_ALARM = "com.r1.btreconnect.RETRY_ALARM";
    public static final String EXTRA_MAC = "mac";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_ENABLED = "enabled";

    // Resolved dynamically via reflection (Android 5.1.1 = 10, newer Android = 11)
    public static final int PROFILE_A2DP_SINK = resolveProfileId("A2DP_SINK", 10);
    public static final int PROFILE_AVRCP_CONTROLLER = resolveProfileId("AVRCP_CONTROLLER", 11);
    // Android 5.1.1 uses "a2dp.sink", Android 6+ uses "a2dp-sink"
    public static final String ACTION_A2DP_SINK_STATE_CHANGED_L =
            "android.bluetooth.a2dp.sink.profile.action.CONNECTION_STATE_CHANGED";
    public static final String ACTION_A2DP_SINK_STATE_CHANGED_M =
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED";

    // Phicomm R1 MessageDispatchManager ("msgcenter") BT mode command
    private static final int PHICOMM_MSG_TYPE_BT = 64; // 0x40 -> MsgHandler.handleBtMessage
    private static final int PHICOMM_BT_START_WAITING = 1; // EasyPlayer.startWaitingExternalConnect()

    private static final String PREFS_NAME = "r1_bt_prefs";
    private static final String KEY_LAST_MAC = "last_mac";
    private static final String KEY_LAST_NAME = "last_name";
    private static final String KEY_AUTO_RECONNECT = "auto_reconnect";
    private static final String KEY_KEEP_BT_ON = "keep_bt_on";

    private static final long FAST_RETRY_MS = 12_000L;
    private static final long SLOW_RETRY_MS = 25_000L;
    private static final int FAST_RETRY_LIMIT = 10;
    private static final int MAX_LOG_LINES = 60;
    // EasyPlayer.startWaitExternalConnectTimer() times out at 90s (0x15f90)
    private static final long PHICOMM_WAITING_TTL_MS = 85_000L;

    private static final LinkedList<String> sLogs = new LinkedList<String>();
    private static volatile String sCurrentStateText = "初始化中...";
    private static volatile String sConnectedDeviceText = "未连接";
    private static volatile String sLastErrorText = "";
    private static volatile boolean sRunning = false;

    private SharedPreferences mPrefs;
    private BluetoothAdapter mAdapter;
    private BluetoothProfile mA2dpSinkProxy;
    private Handler mHandler;
    private AlarmManager mAlarmManager;
    private PendingIntent mRetryPendingIntent;

    private boolean mReceiverRegistered = false;
    private boolean mProxyBinding = false;
    private boolean mPhicommWaitingModeReady = false;
    private boolean mForceEnterModeOnNextAttempt = false;
    private int mRetryCount = 0;
    private int mQuickKickCount = 0;
    private long mLastConnectAttemptMs = 0L;
    private long mLastConnectedAtMs = 0L;
    private long mLastPhicommModeReqMs = 0L;

    private static int resolveProfileId(String fieldName, int fallback) {
        try {
            return BluetoothProfile.class.getField(fieldName).getInt(null);
        } catch (Throwable t) {
            return fallback;
        }
    }

    public static synchronized List<String> getLogsSnapshot() {
        return new ArrayList<String>(sLogs);
    }

    public static String getCurrentStateText() {
        return sCurrentStateText;
    }

    public static String getConnectedDeviceText() {
        return sConnectedDeviceText;
    }

    public static String getLastErrorText() {
        return sLastErrorText;
    }

    public static boolean isRunning() {
        return sRunning;
    }

    private void addLog(String msg) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] " + msg;
        Log.i(TAG, msg);
        synchronized (sLogs) {
            sLogs.addFirst(line);
            while (sLogs.size() > MAX_LOG_LINES) {
                sLogs.removeLast();
            }
        }
        notifyUi();
    }

    private void notifyUi() {
        Intent i = new Intent(ACTION_UI_UPDATE);
        sendBroadcast(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = true;
        mHandler = new Handler(Looper.getMainLooper());
        mPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        mAdapter = BluetoothAdapter.getDefaultAdapter();
        mAlarmManager = (AlarmManager) getSystemService(Context.ALARM_SERVICE);

        Intent alarmIntent = new Intent(this, BtReconnectService.class);
        alarmIntent.setAction(ACTION_RETRY_ALARM);
        mRetryPendingIntent = PendingIntent.getService(
                this, 1001, alarmIntent, PendingIntent.FLAG_UPDATE_CURRENT);

        startForegroundNotification("守护服务运行中");
        registerReceivers();
        addLog("服务启动 (R1 A2DP_SINK=" + PROFILE_A2DP_SINK + " 守护)");
        dumpDiagnostics("onCreate");

        if (mAdapter != null) {
            if (mAdapter.isEnabled()) {
                bindA2dpSinkProxy();
            } else if (isKeepBtOn()) {
                addLog("蓝牙当前关闭，尝试开启蓝牙...");
                mAdapter.enable();
            }
        } else {
            sCurrentStateText = "无蓝牙适配器";
            addLog("错误: BluetoothAdapter.getDefaultAdapter() 返回 null");
        }
    }

    private void startForegroundNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this)
                .setContentTitle("R1 蓝牙自动回连")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(1, n);
    }

    private void registerReceivers() {
        if (mReceiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
        filter.addAction(ACTION_A2DP_SINK_STATE_CHANGED_L);
        filter.addAction(ACTION_A2DP_SINK_STATE_CHANGED_M);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(ACTION_CONNECT_NOW);
        filter.addAction(ACTION_ENTER_BT_MODE);
        filter.addAction(ACTION_SET_TARGET);
        filter.addAction(ACTION_TOGGLE_AUTO);
        filter.addAction(ACTION_TOGGLE_KEEP_ON);
        filter.addAction(ACTION_DUMP_STATUS);
        registerReceiver(mReceiver, filter);
        mReceiverRegistered = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            boolean fromBoot = intent.getBooleanExtra(EXTRA_FROM_BOOT, false);
            if (ACTION_RETRY_ALARM.equals(action)) {
                handleRetryTick("alarm");
            } else if (ACTION_CONNECT_NOW.equals(action)) {
                mRetryCount = 0;
                mQuickKickCount = 0;
                mForceEnterModeOnNextAttempt = true;
                attemptReconnect("manual_service");
            } else if (fromBoot) {
                addLog("收到开机广播，10 秒后自动进入蓝牙模式并回连上次设备");
                mRetryCount = 0;
                mQuickKickCount = 0;
                mPhicommWaitingModeReady = false;
                mForceEnterModeOnNextAttempt = true;
                scheduleRetry(10_000L);
                // Follow-up check at +25s in case EchoService/Bluetooth restarts during boot
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAnyA2dpSinkConnected() && isAutoReconnect()) {
                            mForceEnterModeOnNextAttempt = true;
                            ensureBluetoothAndProxy("boot_followup");
                        }
                    }
                }, 25_000L);
            } else {
                ensureBluetoothAndProxy("startCommand");
            }
        }
        return START_STICKY;
    }

    private boolean isPhicommWaitingLikelyActive() {
        if (!mPhicommWaitingModeReady) return false;
        long age = SystemClock.elapsedRealtime() - mLastPhicommModeReqMs;
        if (age > PHICOMM_WAITING_TTL_MS) {
            mPhicommWaitingModeReady = false;
            return false;
        }
        if (mAdapter != null && mAdapter.getScanMode() == BluetoothAdapter.SCAN_MODE_NONE) {
            mPhicommWaitingModeReady = false;
            return false;
        }
        return true;
    }

    private boolean requestPhicommBluetoothMode(String reason, boolean force) {
        long now = SystemClock.elapsedRealtime();
        if (!force && isPhicommWaitingLikelyActive() && (now - mLastPhicommModeReqMs) < 5_000L) {
            return true;
        }
        try {
            Object msgCenter = getSystemService("msgcenter");
            if (msgCenter == null) {
                addLog("[" + reason + "] msgcenter 服务为 null");
                return false;
            }
            Method sendMsg = msgCenter.getClass().getMethod(
                    "sendMessage", int.class, int.class, int.class, Parcelable.class);
            sendMsg.invoke(msgCenter, PHICOMM_MSG_TYPE_BT, PHICOMM_BT_START_WAITING, -1, null);
            mLastPhicommModeReqMs = now;
            mPhicommWaitingModeReady = true;
            addLog("[" + reason + "] 已通知原厂 EchoService 进入蓝牙模式");
            return true;
        } catch (Throwable t) {
            Throwable cause = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            addLog("[" + reason + "] 通知 msgcenter 异常: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            Log.e(TAG, "requestPhicommBluetoothMode error", cause);
            return false;
        }
    }

    /**
     * Quietly restores Page Scan (SCAN_MODE_CONNECTABLE, without blue light) when EchoService
     * times out after 90s and sets SCAN_MODE_NONE, so any paired phone/PC can still initiate
     * connection to Phicomm R1 at any time without pressing the top button 3 times.
     */
    private void ensureQuietConnectableScanMode(String reason) {
        if (mAdapter == null || !mAdapter.isEnabled() || !isKeepBtOn()) return;
        if (isAnyA2dpSinkConnected()) return;
        if (mAdapter.getScanMode() == BluetoothAdapter.SCAN_MODE_NONE) {
            try {
                Method setScanMode = BluetoothAdapter.class.getMethod("setScanMode", int.class);
                Object res = setScanMode.invoke(mAdapter, BluetoothAdapter.SCAN_MODE_CONNECTABLE);
                addLog("[" + reason + "] 已静默恢复可连接模式(CONNECTABLE) => " + res);
            } catch (Throwable t) {
                Log.w(TAG, "ensureQuietConnectableScanMode failed", t);
            }
        }
    }

    private void ensureBluetoothAndProxy(String reason) {
        if (mAdapter == null) return;
        if (!mAdapter.isEnabled()) {
            if (isKeepBtOn()) {
                addLog("[" + reason + "] 检测到蓝牙关闭，正在重新打开...");
                mAdapter.enable();
            }
            return;
        }
        if (mA2dpSinkProxy == null && !mProxyBinding) {
            bindA2dpSinkProxy();
        } else if (mA2dpSinkProxy != null && isAutoReconnect() && !isAnyA2dpSinkConnected()) {
            if (!isTargetCurrentlyConnecting()) {
                scheduleRetry(3_000L);
            }
        }
    }

    private void bindA2dpSinkProxy() {
        if (mAdapter == null || !mAdapter.isEnabled() || mProxyBinding) return;
        try {
            mProxyBinding = true;
            boolean ok = mAdapter.getProfileProxy(this, mProfileListener, PROFILE_A2DP_SINK);
            if (!ok) mProxyBinding = false;
            addLog("请求绑定 A2DP_SINK(" + PROFILE_A2DP_SINK + ") 代理: " + ok);
        } catch (Throwable t) {
            mProxyBinding = false;
            addLog("绑定 A2DP_SINK 代理异常: " + t.getMessage());
        }
    }

    private final BluetoothProfile.ServiceListener mProfileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile != PROFILE_A2DP_SINK) return;
            mProxyBinding = false;
            mA2dpSinkProxy = proxy;
            addLog("A2DP_SINK 代理已绑定");

            List<BluetoothDevice> connected = safeGetConnectedDevices();
            if (!connected.isEmpty()) {
                onConnectedToDevice(connected.get(0), "proxy_initial");
            } else {
                sConnectedDeviceText = "未连接";
                sCurrentStateText = "等待回连";
                notifyUi();
                if (isAutoReconnect()) {
                    mRetryCount = 0;
                    mForceEnterModeOnNextAttempt = true;
                    scheduleRetry(3_000L);
                }
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile == PROFILE_A2DP_SINK) {
                addLog("A2DP_SINK 代理已断开");
                mProxyBinding = false;
                mA2dpSinkProxy = null;
                sCurrentStateText = "蓝牙服务断开";
                notifyUi();
            }
        }
    };

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                addLog("蓝牙适配器状态: " + adapterStateName(state));
                if (state == BluetoothAdapter.STATE_ON) {
                    mPhicommWaitingModeReady = false;
                    mForceEnterModeOnNextAttempt = true;
                    bindA2dpSinkProxy();
                    if (isAutoReconnect()) {
                        mRetryCount = 0;
                        scheduleRetry(4_000L);
                    }
                } else if (state == BluetoothAdapter.STATE_OFF) {
                    mProxyBinding = false;
                    mPhicommWaitingModeReady = false;
                    mA2dpSinkProxy = null;
                    sConnectedDeviceText = "未连接";
                    sCurrentStateText = "蓝牙已关闭";
                    notifyUi();
                    if (isKeepBtOn()) {
                        addLog("防关闭保护: 3 秒后重新开启蓝牙");
                        mHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (mAdapter != null && !mAdapter.isEnabled() && isKeepBtOn()) {
                                    mAdapter.enable();
                                }
                            }
                        }, 3_000L);
                    }
                }
            } else if (BluetoothAdapter.ACTION_SCAN_MODE_CHANGED.equals(action)) {
                int mode = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, -1);
                addLog("扫描模式: " + scanModeName(mode));
                if (mode == BluetoothAdapter.SCAN_MODE_NONE && !isAnyA2dpSinkConnected()) {
                    // EchoService exited WaitingConnect (90s timeout or disconnect)
                    mPhicommWaitingModeReady = false;
                    if (isKeepBtOn()) {
                        mHandler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                ensureQuietConnectableScanMode("timeout_guard");
                            }
                        }, 1_500L);
                    }
                }
            } else if (ACTION_A2DP_SINK_STATE_CHANGED_L.equals(action)
                    || ACTION_A2DP_SINK_STATE_CHANGED_M.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                int prev = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1);
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                String devDesc = formatDevice(dev);
                addLog("A2DP_SINK: " + profileStateName(prev) + " -> " + profileStateName(state) + " [" + devDesc + "]");

                if (state == BluetoothProfile.STATE_CONNECTED && dev != null) {
                    mLastConnectedAtMs = SystemClock.elapsedRealtime();
                    mPhicommWaitingModeReady = false;
                    onConnectedToDevice(dev, "a2dp_sink");
                } else if (state == BluetoothProfile.STATE_CONNECTING && dev != null) {
                    sCurrentStateText = "正在连接 " + devDesc;
                    notifyUi();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    mPhicommWaitingModeReady = false;
                    if (!isAnyA2dpSinkConnected()) {
                        long connectedDuration = (mLastConnectedAtMs > 0L)
                                ? (SystemClock.elapsedRealtime() - mLastConnectedAtMs) : 999_999L;
                        sConnectedDeviceText = "未连接";
                        notifyUi();

                        if (isAutoReconnect()) {
                            // If disconnected within 3s of connecting, EchoService likely rejected it
                            // because it was not yet in WaitingConnect mode -> fast recover!
                            if (prev == BluetoothProfile.STATE_DISCONNECTING && connectedDuration < 3_000L && mQuickKickCount < 3) {
                                mQuickKickCount++;
                                sCurrentStateText = "正在唤醒原厂蓝牙通道重试(" + mQuickKickCount + ")...";
                                addLog("检测到连接瞬间被断开(" + connectedDuration + "ms)，立即唤醒 EchoService 重连");
                                mForceEnterModeOnNextAttempt = true;
                                scheduleRetry(1_800L);
                            } else {
                                mQuickKickCount = 0;
                                mRetryCount = 0;
                                sCurrentStateText = "已断开，自动搜索回连中";
                                startForegroundNotification("已断开，等待自动回连");
                                // Only force blue-light waiting mode once right after a real disconnect
                                if (prev == BluetoothProfile.STATE_CONNECTED || prev == BluetoothProfile.STATE_DISCONNECTING) {
                                    mForceEnterModeOnNextAttempt = true;
                                }
                                scheduleRetry(5_000L);
                            }
                        } else {
                            sCurrentStateText = "已断开（自动回连已关）";
                            startForegroundNotification("已断开");
                        }
                        notifyUi();
                    }
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                addLog("ACL 已连接: " + formatDevice(dev));
                // Crucial: ACL connects ~200ms BEFORE A2DP_SINK reaches STATE_CONNECTED.
                // If EchoService timed out (>90s idle), waking EchoService right here ensures
                // EchoService accepts the incoming/reconnecting A2DP Sink on the very first try!
                if (dev != null
                        && dev.getBondState() == BluetoothDevice.BOND_BONDED
                        && dev.getType() != BluetoothDevice.DEVICE_TYPE_LE
                        && !isAnyA2dpSinkConnected()
                        && !isPhicommWaitingLikelyActive()) {
                    requestPhicommBluetoothMode("acl_wakeup", true);
                }
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                addLog("ACL 已断开: " + formatDevice(dev));
                if (isAutoReconnect()) {
                    mHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAnyA2dpSinkConnected() && !isTargetCurrentlyConnecting()) {
                                sConnectedDeviceText = "未连接";
                                sCurrentStateText = "设备已断开，自动搜索回连中";
                                notifyUi();
                                mRetryCount = 0;
                                scheduleRetry(4_000L);
                            }
                        }
                    }, 3_000L);
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                addLog("配对状态变化: " + formatDevice(dev) + " -> " + bond);
                notifyUi();
            } else if (ACTION_CONNECT_NOW.equals(action)) {
                mRetryCount = 0;
                mQuickKickCount = 0;
                mForceEnterModeOnNextAttempt = true;
                attemptReconnect("manual_btn");
            } else if (ACTION_ENTER_BT_MODE.equals(action)) {
                requestPhicommBluetoothMode("manual_bt_mode", true);
            } else if (ACTION_SET_TARGET.equals(action)) {
                String mac = intent.getStringExtra(EXTRA_MAC);
                String name = intent.getStringExtra(EXTRA_NAME);
                if (mac != null && mac.length() > 0) {
                    saveLastDevice(mac, name != null ? name : mac);
                    addLog("手动指定回连目标: " + name + " (" + mac + ")");
                    mRetryCount = 0;
                    mQuickKickCount = 0;
                    mForceEnterModeOnNextAttempt = true;
                    attemptReconnect("set_target");
                }
            } else if (ACTION_TOGGLE_AUTO.equals(action)) {
                boolean enabled = intent.getBooleanExtra(EXTRA_ENABLED, !isAutoReconnect());
                mPrefs.edit().putBoolean(KEY_AUTO_RECONNECT, enabled).apply();
                addLog("自动回连开关: " + (enabled ? "开启" : "关闭"));
                if (enabled) {
                    mRetryCount = 0;
                    mQuickKickCount = 0;
                    mForceEnterModeOnNextAttempt = true;
                    scheduleRetry(2_000L);
                } else {
                    cancelRetry();
                    sCurrentStateText = isAnyA2dpSinkConnected() ? "已连接" : "自动回连已暂停";
                }
                notifyUi();
            } else if (ACTION_TOGGLE_KEEP_ON.equals(action)) {
                boolean enabled = intent.getBooleanExtra(EXTRA_ENABLED, !isKeepBtOn());
                mPrefs.edit().putBoolean(KEY_KEEP_BT_ON, enabled).apply();
                addLog("蓝牙防关闭保护: " + (enabled ? "开启" : "关闭"));
                notifyUi();
            } else if (ACTION_DUMP_STATUS.equals(action)) {
                dumpDiagnostics("broadcast_dump");
            }
        }
    };

    private void onConnectedToDevice(BluetoothDevice dev, String source) {
        String mac = dev.getAddress();
        String name = dev.getName();
        if (name == null || name.trim().isEmpty()) {
            name = mac;
        }
        saveLastDevice(mac, name);
        cancelRetry();
        mRetryCount = 0;
        mForceEnterModeOnNextAttempt = false;
        sLastErrorText = "";
        sConnectedDeviceText = name + " (" + mac + ")";
        sCurrentStateText = "已连接";
        startForegroundNotification("已连接: " + name);
        addLog("已连接 [" + source + "]: " + name + " (" + mac + ")，已记住为最近设备");

        // Reset quick-kick counter only after connection stays stable for >4s
        final String stableMac = mac;
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                List<BluetoothDevice> list = safeGetConnectedDevices();
                for (BluetoothDevice d : list) {
                    if (stableMac.equalsIgnoreCase(d.getAddress())) {
                        mQuickKickCount = 0;
                        break;
                    }
                }
            }
        }, 4_000L);
    }

    private void handleRetryTick(String trigger) {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wl = null;
        try {
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "R1BtReconnect:Retry");
                wl.acquire(4_000L);
            }
            attemptReconnect(trigger);
        } finally {
            if (wl != null && wl.isHeld()) {
                wl.release();
            }
        }
    }

    private void attemptReconnect(String trigger) {
        if (!isAutoReconnect() && "alarm".equals(trigger)) {
            return;
        }
        if (mAdapter == null) return;

        if (!mAdapter.isEnabled()) {
            if (isKeepBtOn()) {
                addLog("[" + trigger + "] 蓝牙未开启，尝试开启...");
                mAdapter.enable();
                scheduleNextRetry();
            }
            return;
        }

        if (mA2dpSinkProxy == null) {
            addLog("[" + trigger + "] A2DP_SINK 代理未就绪，重新绑定...");
            bindA2dpSinkProxy();
            scheduleNextRetry();
            return;
        }

        List<BluetoothDevice> connected = safeGetConnectedDevices();
        if (!connected.isEmpty()) {
            onConnectedToDevice(connected.get(0), "already_connected");
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if ("alarm".equals(trigger) && (now - mLastConnectAttemptMs) < 1_500L) {
            return;
        }
        mLastConnectAttemptMs = now;

        BluetoothDevice target = resolveTargetDevice();
        if (target == null) {
            sCurrentStateText = "无已配对目标设备（请先点“进入原厂蓝牙模式”并用手机/电脑配对）";
            addLog("[" + trigger + "] 未找到已配对的蓝牙设备");
            notifyUi();
            scheduleRetry(30_000L);
            return;
        }

        if (target.getBondState() != BluetoothDevice.BOND_BONDED) {
            sCurrentStateText = "目标设备未配对: " + formatDevice(target);
            addLog("[" + trigger + "] 目标设备已取消配对: " + formatDevice(target));
            notifyUi();
            return;
        }

        int connState = safeGetConnectionState(target);
        if (connState == BluetoothProfile.STATE_CONNECTED) {
            onConnectedToDevice(target, "state_check");
            return;
        }
        if (connState == BluetoothProfile.STATE_CONNECTING) {
            sCurrentStateText = "正在连接 " + formatDevice(target) + "...";
            addLog("[" + trigger + "] 正在连接中，跳过重复调用");
            scheduleNextRetry();
            return;
        }

        if (mAdapter.isDiscovering()) {
            mAdapter.cancelDiscovery();
        }

        // Only proactively invoke msgcenter(64,1) on boot, manual trigger, disconnect, or quick-kick.
        // During long-term silent polling (after 90s timeout), avoid blinking the blue LED;
        // ACL_CONNECTED will wake EchoService the instant the remote device comes back online!
        boolean needForceMode = mForceEnterModeOnNextAttempt;
        mForceEnterModeOnNextAttempt = false;
        if (needForceMode && !isPhicommWaitingLikelyActive()) {
            if (requestPhicommBluetoothMode(trigger, true)) {
                final BluetoothDevice finalTarget = target;
                final String finalTrigger = trigger;
                mHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        invokeA2dpSinkConnect(finalTarget, finalTrigger);
                    }
                }, 800L);
                return;
            }
        }

        invokeA2dpSinkConnect(target, trigger);
    }

    private void invokeA2dpSinkConnect(BluetoothDevice target, String trigger) {
        if (mA2dpSinkProxy == null || mAdapter == null || !mAdapter.isEnabled()) return;
        List<BluetoothDevice> conn = safeGetConnectedDevices();
        if (!conn.isEmpty()) {
            onConnectedToDevice(conn.get(0), "pre_invoke_check");
            return;
        }
        int connState = safeGetConnectionState(target);
        if (connState == BluetoothProfile.STATE_CONNECTED || connState == BluetoothProfile.STATE_CONNECTING) {
            return;
        }

        mRetryCount++;
        sCurrentStateText = "第 " + mRetryCount + " 次搜寻回连 " + formatDevice(target);
        notifyUi();

        try {
            Method connectMethod = mA2dpSinkProxy.getClass().getMethod("connect", BluetoothDevice.class);
            Object res = connectMethod.invoke(mA2dpSinkProxy, target);
            boolean ok = (res instanceof Boolean) && ((Boolean) res);
            sLastErrorText = "";
            addLog("[" + trigger + "] #" + mRetryCount + " A2dpSink.connect(" + formatDevice(target) + ") => " + ok);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            sLastErrorText = cause.getClass().getSimpleName() + ": " + cause.getMessage();
            addLog("A2dpSink.connect 失败: " + sLastErrorText);
            Log.e(TAG, "A2dpSink.connect InvocationTargetException", cause);
        } catch (Throwable t) {
            sLastErrorText = t.getClass().getSimpleName() + ": " + t.getMessage();
            addLog("A2dpSink.connect 失败: " + sLastErrorText);
            Log.e(TAG, "A2dpSink.connect Throwable", t);
        }

        if (isAutoReconnect()) {
            scheduleNextRetry();
        }
    }

    private boolean isTargetCurrentlyConnecting() {
        BluetoothDevice target = resolveTargetDevice();
        return target != null && safeGetConnectionState(target) == BluetoothProfile.STATE_CONNECTING;
    }

    private BluetoothDevice resolveTargetDevice() {
        if (mAdapter == null) return null;
        Set<BluetoothDevice> bonded = mAdapter.getBondedDevices();
        String savedMac = getLastMac();

        if (savedMac != null && savedMac.length() > 0 && bonded != null) {
            for (BluetoothDevice d : bonded) {
                if (savedMac.equalsIgnoreCase(d.getAddress())) {
                    return d;
                }
            }
        }

        if (bonded != null && !bonded.isEmpty()) {
            BluetoothDevice fallback = null;
            for (BluetoothDevice d : bonded) {
                if (d.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
                    fallback = d;
                    break;
                }
            }
            if (fallback == null) {
                fallback = bonded.iterator().next();
            }
            saveLastDevice(fallback.getAddress(), fallback.getName() != null ? fallback.getName() : fallback.getAddress());
            addLog("未找到历史记录，默认选用已配对设备: " + formatDevice(fallback));
            return fallback;
        }
        return null;
    }

    private void scheduleNextRetry() {
        long delay = (mRetryCount < FAST_RETRY_LIMIT) ? FAST_RETRY_MS : SLOW_RETRY_MS;
        scheduleRetry(delay);
    }

    private void scheduleRetry(long delayMs) {
        cancelRetry();
        if (!isAutoReconnect()) return;
        long triggerAt = SystemClock.elapsedRealtime() + delayMs;
        if (mAlarmManager != null) {
            mAlarmManager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, mRetryPendingIntent);
        } else {
            mHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    handleRetryTick("handler");
                }
            }, delayMs);
        }
    }

    private void cancelRetry() {
        if (mAlarmManager != null && mRetryPendingIntent != null) {
            mAlarmManager.cancel(mRetryPendingIntent);
        }
    }

    private List<BluetoothDevice> safeGetConnectedDevices() {
        List<BluetoothDevice> out = new ArrayList<BluetoothDevice>();
        if (mA2dpSinkProxy == null) return out;
        try {
            List<BluetoothDevice> list = mA2dpSinkProxy.getConnectedDevices();
            if (list != null) out.addAll(list);
        } catch (Throwable t) {
            Log.w(TAG, "getConnectedDevices error", t);
        }
        return out;
    }

    private boolean isAnyA2dpSinkConnected() {
        return !safeGetConnectedDevices().isEmpty();
    }

    private int safeGetConnectionState(BluetoothDevice device) {
        if (mA2dpSinkProxy == null || device == null) return BluetoothProfile.STATE_DISCONNECTED;
        try {
            return mA2dpSinkProxy.getConnectionState(device);
        } catch (Throwable t) {
            return BluetoothProfile.STATE_DISCONNECTED;
        }
    }

    private void dumpDiagnostics(String tag) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== R1 BT STATUS (").append(tag).append(") ===\n");
        if (mAdapter == null) {
            sb.append("Adapter: NULL\n");
        } else {
            sb.append("Adapter: name=").append(mAdapter.getName())
              .append(" addr=").append(mAdapter.getAddress())
              .append(" enabled=").append(mAdapter.isEnabled())
              .append(" state=").append(adapterStateName(mAdapter.getState()))
              .append(" scanMode=").append(scanModeName(mAdapter.getScanMode())).append("\n");
            Set<BluetoothDevice> bonded = mAdapter.getBondedDevices();
            sb.append("BondedCount=").append(bonded == null ? 0 : bonded.size()).append("\n");
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    sb.append("  - ").append(d.getName()).append(" [").append(d.getAddress())
                      .append("] type=").append(d.getType())
                      .append(" a2dpSinkState=").append(profileStateName(safeGetConnectionState(d))).append("\n");
                }
            }
        }
        sb.append("SavedLast=").append(getLastName()).append(" (").append(getLastMac()).append(")\n");
        sb.append("AutoReconnect=").append(isAutoReconnect()).append(" KeepBtOn=").append(isKeepBtOn()).append("\n");
        sb.append("ProxyBound=").append(mA2dpSinkProxy != null)
          .append(" WaitingMode=").append(isPhicommWaitingLikelyActive())
          .append(" Connected=").append(sConnectedDeviceText)
          .append(" LastErr=").append(sLastErrorText);
        Log.i(TAG, sb.toString());
    }

    public String getLastMac() {
        return mPrefs.getString(KEY_LAST_MAC, "");
    }

    public String getLastName() {
        return mPrefs.getString(KEY_LAST_NAME, "暂无记录");
    }

    public boolean isAutoReconnect() {
        return mPrefs.getBoolean(KEY_AUTO_RECONNECT, true);
    }

    public boolean isKeepBtOn() {
        return mPrefs.getBoolean(KEY_KEEP_BT_ON, true);
    }

    private void saveLastDevice(String mac, String name) {
        mPrefs.edit()
                .putString(KEY_LAST_MAC, mac)
                .putString(KEY_LAST_NAME, name)
                .apply();
    }

    private static String formatDevice(BluetoothDevice d) {
        if (d == null) return "null";
        String n = d.getName();
        return (n != null && !n.isEmpty() ? n : "未知设备") + "(" + d.getAddress() + ")";
    }

    private static String adapterStateName(int state) {
        switch (state) {
            case BluetoothAdapter.STATE_OFF: return "OFF";
            case BluetoothAdapter.STATE_TURNING_ON: return "TURNING_ON";
            case BluetoothAdapter.STATE_ON: return "ON";
            case BluetoothAdapter.STATE_TURNING_OFF: return "TURNING_OFF";
            default: return "STATE_" + state;
        }
    }

    private static String scanModeName(int mode) {
        switch (mode) {
            case BluetoothAdapter.SCAN_MODE_NONE: return "NONE";
            case BluetoothAdapter.SCAN_MODE_CONNECTABLE: return "CONNECTABLE";
            case BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE: return "DISCOVERABLE";
            default: return "MODE_" + mode;
        }
    }

    private static String profileStateName(int state) {
        switch (state) {
            case BluetoothProfile.STATE_DISCONNECTED: return "DISCONNECTED";
            case BluetoothProfile.STATE_CONNECTING: return "CONNECTING";
            case BluetoothProfile.STATE_CONNECTED: return "CONNECTED";
            case BluetoothProfile.STATE_DISCONNECTING: return "DISCONNECTING";
            default: return "STATE_" + state;
        }
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        cancelRetry();
        if (mReceiverRegistered) {
            unregisterReceiver(mReceiver);
            mReceiverRegistered = false;
        }
        if (mAdapter != null && mA2dpSinkProxy != null) {
            mAdapter.closeProfileProxy(PROFILE_A2DP_SINK, mA2dpSinkProxy);
            mA2dpSinkProxy = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
