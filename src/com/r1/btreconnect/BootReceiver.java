package com.r1.btreconnect;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "R1BtReconnect";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        boolean isBoot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action);

        // If service is already running, its own dynamic receiver handles BT broadcasts
        if (!isBoot && BtReconnectService.isRunning()) {
            return;
        }

        Log.i(TAG, "BootReceiver starting service for: " + action);
        Intent svc = new Intent(context, BtReconnectService.class);
        if (isBoot) {
            svc.putExtra(BtReconnectService.EXTRA_FROM_BOOT, true);
        }
        svc.putExtra(BtReconnectService.EXTRA_TRIGGER_ACTION, action);
        context.startService(svc);
    }
}
