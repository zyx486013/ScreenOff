package com.tile.screenoff;

import static java.lang.Math.abs;

import android.accessibilityservice.AccessibilityService;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.OvalShape;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.RemoteException;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.ImageView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class GlobalService extends AccessibilityService implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static GlobalService active;
    static boolean connected() { return active != null; }
    static void stopLocal() {
        GlobalService s = active;
        if (s == null) return;
        s.calls.stop();
        s.leaveSpecial();
        s.setWantSpecial(false);
        s.clearKeepAlive();
        if (Build.VERSION.SDK_INT >= 24) s.disableSelf();
    }
    @Override public boolean onUnbind(Intent intent) {
        calls.stop();
        clearKeepAlive();
        if (active == this) active = null;
        return super.onUnbind(intent);
    }

    private static final String TAG = "ScreenOff";

    static final String ACTION_SEND_BINDER = "intent.screenoff.sendBinder";
    static final String ACTION_EXIT = "intent.screenoff.exit";
    static final String ACTION_SCR_OFF = "action.ScrOff";
    static final String ACTION_TOGGLE = "action.Toggle";

    /** 与 ScreenController 中的 ScreenState 一一对应 */
    static final int STATE_OFF = 0;
    static final int STATE_ON = 1;
    static final int STATE_SPECIAL = 2;

    private static final int LONG_PRESS_MS = 400;
    private static final int DOUBLE_TAP_MS = 400;
    private static final int MOVE_SLOP_PX = 4;
    // One fallback timer, only while the user is running with the panel off.
    private static final long KEEPALIVE_CHECK_MS = 60_000L;

    /** 记录用户「想要」处于息屏运行状态，无障碍服务被回收重启后据此自动恢复。 */
    private static final String KEY_WANT_SPECIAL = "want_special";

    private WindowManager windowManager;
    private WindowManager.LayoutParams params;
    private ImageView view;
    private View keepAliveView;
    private WindowManager.LayoutParams keepAliveParams;
    private boolean keepAliveAttached;
    private PowerManager.WakeLock keepScreenOnLock;
    private boolean keepAliveWatchRunning;
    private SharedPreferences sp;
    private boolean exist = false, canmove, doubleTap, shake, volume, onlyLand;
    private int size, sensity, scrOnKey, scrOffKey;
    private float alphaLevel = 0.9f;
    private int screenWidth, screenHeight;
    private OrientationEventListener listener;
    private volatile IScreenOff iScreenOff = null;
    private boolean receiverRegistered = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final CallMonitor calls = new CallMonitor(this, handler, this::onCallStarted);
    private IBinder.DeathRecipient deathRecipient;
    private boolean pressed = false;

    static boolean inCall() { return active != null && active.calls.busy(); }

    static void refreshCallMonitor() {
        if (active != null) active.calls.update(active.sp.getBoolean(CallMonitor.PREF, true));
    }

    private void onCallStarted() {
        pressed = false;
        handler.removeCallbacks(longPressAction);
        // Clear the persisted restore request even when the controller is reconnecting.
        leaveSpecial();
        setWantSpecial(false);
        clearKeepAlive();
    }

    private void leaveSpecial() {
        IScreenOff api = iScreenOff;
        if (api == null) return;
        try {
            int state = api.getNowScreenState();
            if (state == STATE_SPECIAL || (state == STATE_ON && sp.getBoolean(KEY_WANT_SPECIAL, false))) {
                if (isInteractive()) {
                    api.setPowerMode(false);
                    rememberState(STATE_ON);
                } else {
                    api.updateNowScreenState(false);
                    rememberState(STATE_OFF);
                }
            }
        } catch (RemoteException e) {
            onBinderLost();
        }
    }

    private void clearKeepAlive() {
        stopKeepAliveWatch();
        releaseKeepAlive();
        if (listener != null) listener.disable();
    }

    private final Runnable longPressAction = new Runnable() {
        @Override
        public void run() {
            if (pressed) {
                pressed = false;
                screenOff(true);
            }
        }
    };

    private final BroadcastReceiver localReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            myReceiver.onReceive(context, intent);
        }
    };

    private final BroadcastReceiver myReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (action == null) return;
            switch (action) {
                case ACTION_SEND_BINDER: {
                    BinderContainer container = getBinderExtra(intent);
                    if (container == null) break;
                    IBinder binder = container.getBinder();
                    if (binder == null || !binder.pingBinder()) break;
                    unlinkController();
                    deathRecipient = () -> handler.post(() -> {
                        if (iScreenOff != null && iScreenOff.asBinder() == binder) onBinderLost();
                    });
                    try {
                        binder.linkToDeath(deathRecipient, 0);
                    } catch (RemoteException dead) {
                        onBinderLost();
                        break;
                    }
                    iScreenOff = IScreenOff.Stub.asInterface(binder);
                    // 服务重新连上后把悬浮球恢复到正确状态
                    if (exist) windowManager.updateViewLayout(view, params);
                    // 控制器进程可能重启过（内存里的状态会回到 STATE_ON），
                    // 只要用户之前要的是「息屏运行」，这里重新下发一次，保证状态机一致。
                    if (calls.busy()) onCallStarted();
                    else restoreIfWanted();
                    break;
                }
                case Intent.ACTION_SCREEN_OFF: {
                    IScreenOff api = iScreenOff;
                    int now = -1;
                    if (api != null) {
                        try {
                            now = api.getNowScreenState();
                        } catch (RemoteException e) {
                            onBinderLost();
                        }
                    }
                    // 关键区分：
                    //   isInteractive()==true  → 设备还醒着，只是我们的保活窗口被系统回收了
                    //                            （国产 ROM 省电清理、锁屏切换都会触发）。
                    //                            此时绝对不能撤保活，必须立刻重建，否则接着就真睡死。
                    //   isInteractive()==false → 用户按了电源键 / 系统真的休眠，应当老实退出息屏运行。
                    if (now == STATE_SPECIAL && isInteractive() && !calls.busy()) {
                        rememberState(STATE_SPECIAL);
                        // 状态仍是息屏运行，说明用户要的就是这个，标记也要对齐，
                        // 否则心跳会因为 want_special=false 直接退出，失去自愈能力。
                        setWantSpecial(true);
                        ensureKeepAlive();
                        startKeepAliveWatch();
                        break;
                    }
                    // 设备真的进入睡眠：退出息屏运行，交还系统控制
                    if (api != null) {
                        try {
                            api.updateNowScreenState(false);
                        } catch (RemoteException e) {
                            onBinderLost();
                        }
                    }
                    rememberState(STATE_OFF);
                    setWantSpecial(false);
                    clearKeepAlive();
                    break;
                }
                case Intent.ACTION_SCREEN_ON:
                case Intent.ACTION_USER_PRESENT: {
                    IScreenOff api = iScreenOff;
                    if (api == null) break;
                    try {
                        if (api.getNowScreenState() == STATE_SPECIAL) {
                            if (calls.busy()) { onCallStarted(); break; }
                            // 息屏运行中：SurfaceControl 层屏幕仍是关的，
                            // 这里收到亮屏广播不要破坏状态机，只补一次保活。
                            ensureKeepAlive();
                            startKeepAliveWatch();
                            break;
                        }
                        api.updateNowScreenState(true);
                    } catch (RemoteException e) {
                        onBinderLost();
                    }
                    rememberState(STATE_ON);
                    break;
                }
                case ACTION_SCR_OFF:
                    screenOff(intent.getBooleanExtra("state", true));
                    break;
                case ACTION_TOGGLE:
                    toggle();
                    break;
                case ACTION_EXIT:
                    // 用户主动退出：清掉「想要息屏运行」的标记，避免服务重启后又自动关屏
                    setWantSpecial(false);
                    stopKeepAliveWatch();
                    releaseKeepAlive();
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        disableSelf();
                    } else {
                        stopSelf();
                    }
                    break;
            }
        }
    };

    @SuppressWarnings("deprecation")
    private static BinderContainer getBinderExtra(Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return intent.getParcelableExtra("binder", BinderContainer.class);
            }
            return intent.getParcelableExtra("binder");
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent accessibilityEvent) {
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        if (key == null || KEY_WANT_SPECIAL.equals(key)) return;
        if (CallMonitor.PREF.equals(key)) { refreshCallMonitor(); return; }
        if (key.startsWith("x") || key.startsWith("y")) return;

        onlyLand = sharedPreferences.getBoolean("land", false);
        size = dpToPx(sharedPreferences.getInt("size", 50));
        alphaLevel = sharedPreferences.getInt("tran", 90) * 0.01f;
        params.height = size;
        params.width = size;
        params.alpha = alphaLevel;
        canmove = sharedPreferences.getBoolean("canmove", true);
        doubleTap = sharedPreferences.getBoolean("doubleTap", false);
        shake = sharedPreferences.getBoolean("shake", false);
        if ("shake".equals(key)) {
            if (shake && keepAliveWatchRunning) listener.enable();
            else listener.disable();
        }
        sensity = sharedPreferences.getInt("sensity", 10);
        volume = sharedPreferences.getBoolean("volume", false);
        scrOnKey = sharedPreferences.getInt("scrOnKey", 24);
        scrOffKey = sharedPreferences.getInt("scrOffKey", 25);


        updateBubbleVisibility();
        floatWindow();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sp = getSharedPreferences("s", 0);
        windowManager = (WindowManager) getSystemService(Service.WINDOW_SERVICE);

        sensity = sp.getInt("sensity", 10);
        listener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int orientation) {
                if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) return;
                boolean wake = (orientation >= 360 - sensity || orientation <= sensity)
                        || (orientation >= 90 - sensity && orientation <= 90 + sensity)
                        || (orientation >= 180 - sensity && orientation <= 180 + sensity)
                        || (orientation >= 270 - sensity && orientation <= 270 + sensity);
                if (wake) {
                    screenOff(false);
                    this.disable();
                }
            }
        };

        measureScreen();
        size = dpToPx(sp.getInt("size", 50));
        alphaLevel = sp.getInt("tran", 90) * 0.01f;

        params = new WindowManager.LayoutParams(size, size,
                Build.VERSION.SDK_INT >= 22 ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY : WindowManager.LayoutParams.TYPE_SYSTEM_ERROR,
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.RGBA_8888);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        params.alpha = alphaLevel;
        boolean portrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        params.x = sp.getInt("x" + (portrait ? "1" : "2"), 0);
        params.y = sp.getInt("y" + (portrait ? "1" : "2"), 0);

        view = new ImageView(this);
        view.setBackground(ovalBackground());
        view.setImageResource(R.drawable.fw);

        keepAliveView = new View(this);
        // 必须是全屏窗口：1x1 的小窗口在不少 ROM 上不会被 PowerManagerService 认定为
        // 「持有屏幕」的窗口，FLAG_KEEP_SCREEN_ON 形同虚设，系统照常按超时休眠。
        // 全屏 + 不可触摸 + 全透明，用户完全感知不到，但保活一定生效。
        keepAliveParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Build.VERSION.SDK_INT >= 22 ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY : WindowManager.LayoutParams.TYPE_SYSTEM_ERROR,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            keepAliveParams.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        canmove = sp.getBoolean("canmove", true);
        doubleTap = sp.getBoolean("doubleTap", false);
        shake = sp.getBoolean("shake", false);
        volume = sp.getBoolean("volume", false);
        onlyLand = sp.getBoolean("land", false);
        scrOnKey = sp.getInt("scrOnKey", 24);
        scrOffKey = sp.getInt("scrOffKey", 25);

        view.setOnTouchListener(new BubbleTouchListener());

        updateBubbleVisibility();
        floatWindow();


        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(ACTION_SEND_BINDER);
        IntentFilter controls = new IntentFilter();
        controls.addAction(ACTION_SCR_OFF);
        controls.addAction(ACTION_TOGGLE);
        String permission = getPackageName() + ".permission.LOCAL_CONTROL";
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(myReceiver, filter, RECEIVER_EXPORTED);
            registerReceiver(localReceiver, controls, permission, null, RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(myReceiver, filter);
            registerReceiver(localReceiver, controls, permission, null);
        }
        receiverRegistered = true;
        active = this;
        refreshCallMonitor();

        sp.registerOnSharedPreferenceChangeListener(this);

        // 无障碍服务可能被系统回收后重启：如果用户之前要的是「息屏运行」，
        // 这里必须把保活和状态一起恢复，否则手机会直接睡死。
        restoreIfWanted();
    }

    private int dpToPx(int dp) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics());
    }

    private ShapeDrawable ovalBackground() {
        ShapeDrawable oval = new ShapeDrawable(new OvalShape());
        oval.getPaint().setColor(Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? getColor(R.color.bg) : 0xffc1e8ff);
        return oval;
    }

    private class BubbleTouchListener implements View.OnTouchListener {
        int lastX, lastY, paramX, paramY;
        long lastDown = 0;
        boolean moved = false;

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastX = (int) event.getRawX();
                    lastY = (int) event.getRawY();
                    paramX = params.x;
                    paramY = params.y;
                    params.alpha = 1f;
                    if (exist) windowManager.updateViewLayout(view, params);
                    moved = false;
                    pressed = true;
                    handler.removeCallbacks(longPressAction);
                    handler.postDelayed(longPressAction, LONG_PRESS_MS);
                    if (doubleTap) {
                        long now = System.currentTimeMillis();
                        if (now - lastDown <= DOUBLE_TAP_MS) screenOff(false);
                        lastDown = now;
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int dx = (int) event.getRawX() - lastX;
                    int dy = (int) event.getRawY() - lastY;
                    if (abs(dx) > MOVE_SLOP_PX || abs(dy) > MOVE_SLOP_PX) {
                        if (!moved) {
                            moved = true;
                            pressed = false;
                            handler.removeCallbacks(longPressAction);
                        }
                    }
                    if (!canmove) return true;
                    params.x = paramX + dx;
                    params.y = paramY + dy;
                    if (exist) windowManager.updateViewLayout(view, params);
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                case MotionEvent.ACTION_UP:
                default: {
                    pressed = false;
                    handler.removeCallbacks(longPressAction);
                    params.alpha = alphaLevel;
                    if (moved && canmove) snapToEdge();
                    if (exist) windowManager.updateViewLayout(view, params);
                    boolean portrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
                    sp.edit()
                            .putInt("x" + (portrait ? "1" : "2"), params.x)
                            .putInt("y" + (portrait ? "1" : "2"), params.y)
                            .apply();
                    return true;
                }
            }
        }
    }

    /** 松手后贴边并限制在屏幕内，避免悬浮球被拖到屏幕外找不回来。 */
    private void snapToEdge() {
        int maxX = Math.max(0, (screenWidth - size) / 2);
        int maxY = Math.max(0, (screenHeight - size) / 2);
        if (params.x > maxX * 0.86) params.x = maxX;
        else if (params.x < -maxX * 0.86) params.x = -maxX;
        params.x = Math.max(-maxX, Math.min(maxX, params.x));
        params.y = Math.max(-maxY, Math.min(maxY, params.y));
    }

    /**
     * 建立（或重建）保活窗口。
     * <p>
     * 旧版本只在开关屏那一刻挂一次窗口，之后再不检查。一旦系统在息屏后回收了这个
     * overlay（国产 ROM 的省电清理、锁屏切换、旋转等都会触发），FLAG_KEEP_SCREEN_ON
     * 就彻底失效，手机会按系统休眠超时真正睡死 —— 这正是「刚开始好好的，过一会儿
     * 自己熄屏了」的原因。
     * <p>
     * 现在改成幂等操作：无论调用多少次、窗口是否还在，都保证最终有一个活着的
     * keep-screen-on 窗口。配合心跳自检，可以自愈。
     */
    private void ensureKeepAlive() {
        if (windowManager == null || keepAliveView == null) return;
        // 先拿唤醒锁：即使悬浮窗被 ROM 拒绝/回收，也不会按超时休眠锁屏
        acquireKeepScreenLock();
        if (shake) listener.enable();
        try {
            if (keepAliveView.getParent() == null) {
                if (keepAliveAttached) {
                    // 记录说挂着、实际已经掉了，先清掉脏状态
                    try {
                        windowManager.removeViewImmediate(keepAliveView);
                    } catch (Exception ignored) {
                    }
                    keepAliveAttached = false;
                }
                windowManager.addView(keepAliveView, keepAliveParams);
                keepAliveAttached = true;
            }
            keepAliveView.setKeepScreenOn(true);
        } catch (Exception e) {
            Log.w(TAG, "ensureKeepAlive failed", e);
            keepAliveAttached = false;
        }
    }

    /**
     * 真正阻止系统按休眠超时睡死的唤醒锁。
     * <p>
     * 仅靠 overlay 窗口的 FLAG_KEEP_SCREEN_ON 在 MIUI / HyperOS 上无效：
     * 系统会剥掉无障碍悬浮窗的该 flag（dumpsys window 里窗口没有 KEEP_SCREEN_ON，
     * 也不会出现 WorkSource 为 com.tile.screenoff 的 WindowManager 唤醒锁），
     * 于是息屏运行 10 分钟（screen_off_timeout）后 PowerManagerService 照样
     * Going to sleep due to timeout → 锁屏 + 进入 AOD，息屏运行失效。
     * <p>
     * SCREEN_BRIGHT_WAKE_LOCK 会进入 PowerManagerService 的 mWakeLockSummary，
     * 让用户活动超时变成无限，从而不再按 screen_off_timeout 休眠。
     * 它不会点亮被 SurfaceControl 关掉的物理屏，只在用户退出息屏运行 /
     * 设备真的休眠时释放。
     */
    @SuppressWarnings("deprecation")
    private void acquireKeepScreenLock() {
        try {
            if (keepScreenOnLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Service.POWER_SERVICE);
                if (pm == null) return;
                keepScreenOnLock = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "ScreenOff:keepScreenOn");
                keepScreenOnLock.setReferenceCounted(false);
            }
            if (!keepScreenOnLock.isHeld()) keepScreenOnLock.acquire();
        } catch (Throwable t) {
            Log.w(TAG, "acquireKeepScreenLock failed", t);
        }
    }

    private void releaseKeepScreenLock() {
        try {
            if (keepScreenOnLock != null && keepScreenOnLock.isHeld()) {
                keepScreenOnLock.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "releaseKeepScreenLock failed", t);
        }
    }

    /** 撤掉保活窗口，让系统恢复正常的休眠计时。 */
    private void releaseKeepAlive() {
        if (windowManager == null || keepAliveView == null) {
            releaseKeepScreenLock();
            return;
        }
        try {
            keepAliveView.setKeepScreenOn(false);
            if (keepAliveView.getParent() != null) {
                windowManager.removeViewImmediate(keepAliveView);
            }
        } catch (Exception e) {
            Log.w(TAG, "releaseKeepAlive failed", e);
        } finally {
            keepAliveAttached = false;
            releaseKeepScreenLock();
        }
    }

    // Reassert the panel mode on the same main thread as the call receiver.
    // No independent root timer can turn it off after an incoming call.
    private final Runnable keepAliveCheck = new Runnable() {
        @Override public void run() {
            keepAliveWatchRunning = false;
            IScreenOff api = iScreenOff;
            if (api == null || calls.busy() || !sp.getBoolean(KEY_WANT_SPECIAL, false)) {
                clearKeepAlive();
                return;
            }
            try {
                if (!isInteractive() || api.getNowScreenState() == STATE_OFF) {
                    api.updateNowScreenState(false);
                    rememberState(STATE_OFF);
                    setWantSpecial(false);
                    clearKeepAlive();
                    return;
                }
                api.setPowerMode(true);
                ensureKeepAlive();
                startKeepAliveWatch();
            } catch (RemoteException e) {
                onBinderLost();
            }
        }
    };

    private void startKeepAliveWatch() {
        if (keepAliveWatchRunning) return;
        keepAliveWatchRunning = true;
        handler.removeCallbacks(keepAliveCheck);
        handler.postDelayed(keepAliveCheck, KEEPALIVE_CHECK_MS);
    }

    private void stopKeepAliveWatch() {
        keepAliveWatchRunning = false;
        handler.removeCallbacks(keepAliveCheck);
    }

    private boolean isInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Service.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    private boolean isSpecialState() {
        IScreenOff api = iScreenOff;
        if (api == null) return false;
        try {
            return api.getNowScreenState() == STATE_SPECIAL;
        } catch (RemoteException e) {
            onBinderLost();
            return false;
        }
    }

    /** 用户之前要求「息屏运行」，但服务/控制器重连过，就把状态重新拉回来。 */
    private void restoreIfWanted() {
        if (calls.busy() || sp == null || !sp.getBoolean(KEY_WANT_SPECIAL, false)) return;
        if (!isInteractive()) {
            setWantSpecial(false);
            clearKeepAlive();
            return;
        }
        if (iScreenOff == null) return; // 等粘性广播把 Binder 送过来再恢复
        if (isSpecialState()) {
            ensureKeepAlive();
            startKeepAliveWatch();
            return;
        }
        screenOff(true);
    }

    private void setWantSpecial(boolean want) {
        if (sp != null) sp.edit().putBoolean(KEY_WANT_SPECIAL, want).apply();
    }

    void screenOff(boolean off) {
        if (off && calls.busy()) return;
        IScreenOff api = iScreenOff;
        if (api == null) {
            handler.post(() -> Toast.makeText(GlobalService.this, R.string.binder_lost, Toast.LENGTH_SHORT).show());
            return;
        }
        try {
            final int now = api.getNowScreenState();
            if (off) {
                // 0 = 用户真的按了电源键息屏，此时不需要（也不能）再做任何事
                if (now == STATE_OFF) return;
                if (now == STATE_SPECIAL) {
                    // 已经在息屏运行，重复触发只刷新保活，不要重复下发关屏
                    setWantSpecial(true);
                    ensureKeepAlive();
                    startKeepAliveWatch();
                    return;
                }
                api.setPowerMode(true);
                rememberState(STATE_SPECIAL);
                setWantSpecial(true);
                ensureKeepAlive();
                startKeepAliveWatch();
            } else {
                if (now == STATE_ON) {
                    // 本来就是亮的，顺手把可能残留的保活撤掉
                    rememberState(STATE_ON);
                    setWantSpecial(false);
                    clearKeepAlive();
                    return;
                }
                api.setPowerMode(false);
                rememberState(STATE_ON);
                setWantSpecial(false);
                clearKeepAlive();
            }
        } catch (RemoteException e) {
            onBinderLost();
        }
    }

    /** 记录最近状态，供快捷开关磁贴显示。 */
    private void rememberState(int state) {
        getSharedPreferences("state", MODE_PRIVATE).edit().putInt("last", state).apply();
    }

    private void toggle() {
        IScreenOff api = iScreenOff;
        if (api == null) return;
        try {
            screenOff(api.getNowScreenState() != STATE_SPECIAL);
        } catch (RemoteException e) {
            onBinderLost();
        }
    }

    private void unlinkController() {
        if (iScreenOff != null && deathRecipient != null) {
            try { iScreenOff.asBinder().unlinkToDeath(deathRecipient, 0); }
            catch (java.util.NoSuchElementException ignored) {}
        }
        deathRecipient = null;
        iScreenOff = null;
    }

    private void onBinderLost() {
        unlinkController();
        clearKeepAlive();
        handler.post(() -> Toast.makeText(GlobalService.this, R.string.binder_lost, Toast.LENGTH_SHORT).show());
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (!volume || event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0)
            return super.onKeyEvent(event);
        final int keycode = event.getKeyCode();
        if ((keycode != scrOffKey && keycode != scrOnKey) || calls.busyForKey())
            return super.onKeyEvent(event);
        IScreenOff api = iScreenOff;
        if (api == null) return super.onKeyEvent(event);
        try {
            int nowState = api.getNowScreenState();
            // Some ROMs omit SCREEN_ON after the proximity sensor or dialer takes over.
            if (nowState == STATE_OFF && isInteractive()) {
                api.updateNowScreenState(true);
                nowState = STATE_ON;
            }
            if (keycode == scrOffKey && nowState == STATE_ON) {
                screenOff(true);
                return true;
            }
            if (keycode == scrOnKey && nowState == STATE_SPECIAL) {
                screenOff(false);
                return true;
            }
        } catch (RemoteException e) {
            onBinderLost();
        }
        return super.onKeyEvent(event);
    }

    private void updateBubbleVisibility() {
        if (view == null) return;
        boolean portrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        view.setVisibility(portrait && onlyLand ? View.GONE : View.VISIBLE);
    }

    public void floatWindow() {
        if (view == null) return;
        boolean show = sp.getBoolean("float", true);
        try {
            if (show && !exist) {
                windowManager.addView(view, params);
                exist = true;
            } else if (!show && exist) {
                windowManager.removeViewImmediate(view);
                exist = false;
            } else if (exist) {
                windowManager.updateViewLayout(view, params);
            }
        } catch (Exception e) {
            Log.w(TAG, "floatWindow failed", e);
            exist = false;
        }
    }

    void measureScreen() {
        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean portrait = newConfig.orientation == Configuration.ORIENTATION_PORTRAIT;
        updateBubbleVisibility();
        measureScreen();
        params.x = sp.getInt("x" + (portrait ? "1" : "2"), 0);
        params.y = sp.getInt("y" + (portrait ? "1" : "2"), 0);
        view.setBackground(ovalBackground());
        if (exist) {
            try {
                windowManager.updateViewLayout(view, params);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onDestroy() {
        if (active == this) active = null;
        calls.stop();
        unlinkController();
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            try {
                unregisterReceiver(localReceiver);
                unregisterReceiver(myReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        stopKeepAliveWatch();
        releaseKeepAlive();
        // 注意：不清 want_special。服务被系统回收后如果还能重启，要靠它恢复息屏运行。
        try {
            if (exist) windowManager.removeViewImmediate(view);
        } catch (Exception ignored) {
        }
        exist = false;
        if (listener != null) listener.disable();
        if (sp != null) sp.unregisterOnSharedPreferenceChangeListener(this);
        super.onDestroy();
    }

}
