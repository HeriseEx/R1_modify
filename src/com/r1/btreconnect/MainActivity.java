package com.r1.btreconnect;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {
    private static final String PREFS_NAME = "r1_bt_prefs";

    private TextView mTvStatus;
    private TextView mTvConnected;
    private TextView mTvLastTarget;
    private TextView mTvError;
    private TextView mTvLogs;
    private Button mBtnAuto;
    private Button mBtnKeepOn;
    private LinearLayout mBondedContainer;

    private final BroadcastReceiver mUiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUi();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Start foreground daemon service immediately
        startService(new Intent(this, BtReconnectService.class));

        // Build clean 2-column landscape layout optimized for R1's 720x480 screen in scrcpy
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(Color.parseColor("#12161F"));
        root.setPadding(16, 12, 16, 12);

        // Left column: status + controls + paired devices
        ScrollView leftScroll = new ScrollView(this);
        LinearLayout.LayoutParams leftScrollLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.05f);
        leftScrollLp.rightMargin = 12;
        leftScroll.setLayoutParams(leftScrollLp);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        leftScroll.addView(left);

        TextView title = makeText("R1 蓝牙自动回连", 18, "#FFFFFF", true);
        left.addView(title);

        mTvStatus = makeText("状态: 初始化...", 13, "#7DD3FC", false);
        mTvConnected = makeText("当前连接: 未连接", 13, "#86EFAC", false);
        mTvLastTarget = makeText("上次设备: 暂无", 13, "#FDE68A", false);
        mTvError = makeText("", 12, "#FCA5A5", false);
        left.addView(mTvStatus);
        left.addView(mTvConnected);
        left.addView(mTvLastTarget);
        left.addView(mTvError);

        // Action buttons row 1
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setPadding(0, 8, 0, 4);

        Button btnConnectNow = makeButton("立即回连", "#2563EB");
        btnConnectNow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendBroadcast(new Intent(BtReconnectService.ACTION_CONNECT_NOW));
            }
        });

        Button btnDiscoverable = makeButton("开启蓝牙配对", "#0F766E");
        btnDiscoverable.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendBroadcast(new Intent(BtReconnectService.ACTION_ENTER_BT_MODE));
            }
        });

        row1.addView(btnConnectNow, makeWeightLp(6));
        row1.addView(btnDiscoverable, makeWeightLp(0));
        left.addView(row1);

        // Toggle buttons row 2
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setPadding(0, 4, 0, 8);

        mBtnAuto = makeButton("自动回连: 开", "#15803D");
        mBtnAuto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendBroadcast(new Intent(BtReconnectService.ACTION_TOGGLE_AUTO));
            }
        });

        mBtnKeepOn = makeButton("防关蓝牙: 开", "#15803D");
        mBtnKeepOn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendBroadcast(new Intent(BtReconnectService.ACTION_TOGGLE_KEEP_ON));
            }
        });

        row2.addView(mBtnAuto, makeWeightLp(6));
        row2.addView(mBtnKeepOn, makeWeightLp(0));
        left.addView(row2);

        TextView bondedTitle = makeText("已配对设备（点击设为目标并连接）：", 13, "#CBD5E1", true);
        left.addView(bondedTitle);

        mBondedContainer = new LinearLayout(this);
        mBondedContainer.setOrientation(LinearLayout.VERTICAL);
        left.addView(mBondedContainer);

        // Right column: live logs
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackgroundColor(Color.parseColor("#1E2433"));
        right.setPadding(10, 8, 10, 8);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.95f);
        right.setLayoutParams(rightLp);

        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView logTitle = makeText("实时运行日志", 13, "#E2E8F0", true);
        Button btnRefresh = makeButton("刷新", "#475569");
        btnRefresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshUi();
            }
        });
        logHeader.addView(logTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        logHeader.addView(btnRefresh, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        right.addView(logHeader);

        ScrollView logScroll = new ScrollView(this);
        mTvLogs = makeText("", 11, "#CBD5E1", false);
        mTvLogs.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(mTvLogs);
        right.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(leftScroll);
        root.addView(right);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerReceiver(mUiReceiver, new IntentFilter(BtReconnectService.ACTION_UI_UPDATE));
        refreshUi();
    }

    @Override
    protected void onPause() {
        unregisterReceiver(mUiReceiver);
        super.onPause();
    }

    private void refreshUi() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String lastMac = prefs.getString("last_mac", "");
        String lastName = prefs.getString("last_name", "暂无记录");
        boolean autoOn = prefs.getBoolean("auto_reconnect", true);
        boolean keepOn = prefs.getBoolean("keep_bt_on", true);

        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        String btInfo = (adapter != null && adapter.isEnabled()) ? "蓝牙开" : "蓝牙关";
        mTvStatus.setText("状态: [" + btInfo + "] " + BtReconnectService.getCurrentStateText());
        mTvConnected.setText("当前连接: " + BtReconnectService.getConnectedDeviceText());
        mTvLastTarget.setText("上次设备: " + lastName + (lastMac.isEmpty() ? "" : " (" + lastMac + ")"));

        String err = BtReconnectService.getLastErrorText();
        mTvError.setText(err == null || err.isEmpty() ? "" : "最近异常: " + err);
        mTvError.setVisibility(err == null || err.isEmpty() ? View.GONE : View.VISIBLE);

        mBtnAuto.setText(autoOn ? "自动回连: 开" : "自动回连: 关");
        mBtnAuto.setBackgroundColor(Color.parseColor(autoOn ? "#15803D" : "#475569"));
        mBtnKeepOn.setText(keepOn ? "防关蓝牙: 开" : "防关蓝牙: 关");
        mBtnKeepOn.setBackgroundColor(Color.parseColor(keepOn ? "#15803D" : "#475569"));

        // Populate bonded devices
        mBondedContainer.removeAllViews();
        if (adapter != null && adapter.isEnabled()) {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) {
                mBondedContainer.addView(makeText("  （暂无已配对设备，请先用手机/电脑搜索 Phicomm_R1 配对）", 12, "#94A3B8", false));
            } else {
                for (final BluetoothDevice d : bonded) {
                    final String mac = d.getAddress();
                    final String name = (d.getName() != null && !d.getName().isEmpty()) ? d.getName() : mac;
                    boolean isTarget = mac.equalsIgnoreCase(lastMac);
                    Button b = makeButton((isTarget ? "★ " : "") + name + " [" + mac + "]",
                            isTarget ? "#B45309" : "#334155");
                    b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
                    b.setPadding(12, 8, 12, 8);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.topMargin = 6;
                    b.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            Intent i = new Intent(BtReconnectService.ACTION_SET_TARGET);
                            i.putExtra(BtReconnectService.EXTRA_MAC, mac);
                            i.putExtra(BtReconnectService.EXTRA_NAME, name);
                            sendBroadcast(i);
                        }
                    });
                    mBondedContainer.addView(b, lp);
                }
            }
        }

        // Update logs
        List<String> logs = BtReconnectService.getLogsSnapshot();
        StringBuilder sb = new StringBuilder();
        for (String line : logs) {
            sb.append(line).append("\n");
        }
        mTvLogs.setText(sb.toString());
    }

    private TextView makeText(String text, float sp, String hexColor, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(Color.parseColor(hexColor));
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 3, 0, 3);
        return tv;
    }

    private Button makeButton(String text, String hexBg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(12);
        b.setBackgroundColor(Color.parseColor(hexBg));
        b.setAllCaps(false);
        b.setMinimumHeight(0);
        b.setMinHeight(0);
        b.setPadding(10, 8, 10, 8);
        return b;
    }

    private LinearLayout.LayoutParams makeWeightLp(int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = rightMargin;
        return lp;
    }
}
