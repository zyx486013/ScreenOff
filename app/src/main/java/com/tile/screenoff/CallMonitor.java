package com.tile.screenoff;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import android.util.Log;

/** Main thread only. No number, call log, audio or polling. */
final class CallMonitor extends BroadcastReceiver {
    static final String PREF = "call_wake";

    static boolean permitted(Context context) {
        return context.checkCallingOrSelfPermission(Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private final Context context;
    private final Handler handler;
    private final Runnable onStart;
    private final Runnable reconcile = () -> setBusy(systemBusy());
    private boolean registered;
    private boolean busy;
    private long lastSignal;

    CallMonitor(Context context, Handler handler, Runnable onStart) {
        this.context = context;
        this.handler = handler;
        this.onStart = onStart;
    }

    void update(boolean wanted) {
        if (!wanted || !permitted(context)) {
            stop();
            return;
        }
        if (registered) return;
        IntentFilter filter = new IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED);
        // Telephony broadcasts can originate from the privileged phone process.
        try {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(this, filter, Context.RECEIVER_EXPORTED);
            else context.registerReceiver(this, filter);
            registered = true;
            setBusy(systemBusy());
        } catch (SecurityException denied) {
            Log.w("ScreenOff", "Phone state listener unavailable", denied);
        }
    }

    @Override public void onReceive(Context ignored, Intent intent) {
        if (!registered || !TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) return;
        String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        handler.removeCallbacks(reconcile);
        lastSignal = SystemClock.uptimeMillis();
        if (TelephonyManager.EXTRA_STATE_RINGING.equals(state)
                || TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state)) {
            setBusy(true);
        } else if (TelephonyManager.EXTRA_STATE_IDLE.equals(state)) {
            // Another SIM may still be in a call. Telecom may also lag the IDLE broadcast.
            setBusy(systemBusy());
            if (busy) handler.postDelayed(reconcile, 500);
        }
    }

    private boolean systemBusy() {
        try {
            TelecomManager telecom = (TelecomManager) context.getSystemService(Context.TELECOM_SERVICE);
            return telecom != null && telecom.isInCall();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void setBusy(boolean value) {
        if (busy == value) return;
        busy = value;
        if (busy) onStart.run();
    }

    boolean busy() { return busy; }

    boolean busyForKey() {
        // Recover on the next shortcut if a vendor dropped the final IDLE broadcast.
        if (busy && SystemClock.uptimeMillis() - lastSignal > 1000) reconcile.run();
        return busy;
    }

    void stop() {
        handler.removeCallbacks(reconcile);
        if (registered) context.unregisterReceiver(this);
        registered = false;
        busy = false;
    }
}
