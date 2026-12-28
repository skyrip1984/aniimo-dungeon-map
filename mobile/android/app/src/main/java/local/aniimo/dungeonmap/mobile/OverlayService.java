package local.aniimo.dungeonmap.mobile;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.AppOpsManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

public final class OverlayService extends Service {
    static final String START = "local.aniimo.mobile.START";
    static final String STOP = "local.aniimo.mobile.STOP";
    static final String COLLAPSE = "local.aniimo.mobile.COLLAPSE";
    static final String UNLOCK = "local.aniimo.mobile.UNLOCK";

    private static volatile boolean running = false;
    private static final String CHANNEL = "floating-map";
    private static final int NOTICE = 41;

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context visual;
    private WindowManager wm;
    private WindowManager.LayoutParams params;
    private FrameLayout root;
    private ImageButton bubble;
    private LinearLayout menuBar;
    private MapPanel panel;
    private View unlockChip;
    private WindowManager.LayoutParams unlockParams;
    private DungeonView peekView;
    private boolean peeking = false;
    private SharedPreferences prefs;
    private OverlayGeometry.Box safe, fullScreen, buttonBox, expandedBox, dragOrigin;
    private int screenWidth = 1080, screenHeight = 1920;
    private int visibleTopInset = 0;
    private String orientation = "portrait";
    private boolean expanded = false, locked = false, picking = false, menuOpen = false, menuOnLeft = true;
    private boolean lockedAutoHidden = false;
    private boolean tucked = false, tuckLeft = true, destroyed = false, receiverRegistered = false;
    private boolean currentDark = false;
    private int lastMatchedMapId = -1;
    private ValueAnimator animation;
    private ValueAnimator hideAnim;
    private AppOpsManager appOps;

    private final LiveTrackingState.Listener trackingListener = snapshot -> {
        if (destroyed || panel == null) return;
        if (snapshot.captureActive && snapshot.matchedMapId > 0 && snapshot.matchedMapId != lastMatchedMapId) {
            lastMatchedMapId = snapshot.matchedMapId;
            panel.reload();
            if (!expanded && prefs.getBoolean("tracking.auto_expand", false)) {
                expandFromMenu(false);
            }
        } else if (!snapshot.captureActive) {
            lastMatchedMapId = -1;
        }
        panel.onTrackingUpdated(snapshot);
        updateLockedAutoHide(snapshot);
    };

    private final AppOpsManager.OnOpChangedListener permissionChange = (op, name) -> {
        if (getPackageName().equals(name)) {
            main.post(() -> {
                if (!Settings.canDrawOverlays(this)) stopSelf();
            });
        }
    };

    private final SharedPreferences.OnSharedPreferenceChangeListener settingsChange = (p, key) -> {
        if (destroyed || panel == null || key == null || key.startsWith("position.")) return;
        if (key.startsWith("panel.") && !key.equals("panel.reset")) return;
        if (key.startsWith("picker.")) return;
        if (Ui.PREF_THEME.equals(key)) {
            refreshOverlayTheme();
            return;
        }
        panel.reload();
        if (key.equals("lock_auto_hide")) {
            updateLockedAutoHide(LiveTrackingState.get());
            return;
        }
        if ((key.equals("opacity") || key.equals("locked_opacity") || key.equals("lock_auto_dim")) && expanded && !lockedAutoHidden) {
            params.alpha = currentExpandedAlpha();
            updateRootLayout();
        }
        if ((key.equals("size") || key.equals("panel.reset")) && expanded && !locked && animation == null) {
            layoutExpanded();
        }
    };

    // Never hide root on ACTION_SCREEN_OFF: Android naturally hides overlays behind lockscreen
    // and restores them on unlock without losing state or getting stuck invisible.
    private final BroadcastReceiver screenState = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (root == null || destroyed) return;
            String action = intent.getAction();
            if (Intent.ACTION_USER_PRESENT.equals(action)
                || (Intent.ACTION_SCREEN_ON.equals(action)
                    && !getSystemService(KeyguardManager.class).isKeyguardLocked())) {
                root.setVisibility(View.VISIBLE);
                reconcileGeometry();
                if (locked && unlockChip != null) {
                    unlockChip.setVisibility(View.VISIBLE);
                }
            }
        }
    };

    private final Runnable rotateReconcile = this::reconcileGeometry;
    private final Runnable autoTuckRunnable = () -> {
        if (!destroyed && !expanded && !menuOpen && root != null) {
            maybeTuckBubble();
        }
    };

    static boolean isRunning() {
        return running;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = MapRepository.prefs(this);
        locked = false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (COLLAPSE.equals(action)) {
            if (root != null) collapseImmediately();
            return START_NOT_STICKY;
        }
        if (UNLOCK.equals(action)) {
            clearLockState();
            return START_NOT_STICKY;
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (root != null) {
            // Re-ensure overlay is attached, visible, and responsive when user re-launches app icon.
            if (!root.isAttachedToWindow()) {
                try {
                    wm.addView(root, params);
                } catch (RuntimeException ignored) {
                }
            }
            root.setVisibility(View.VISIBLE);
            // Guaranteed launcher-icon escape hatch: never stay stuck locked when user re-opens app.
            if (locked) {
                clearLockState();
                Toast.makeText(this, "已解除悬浮窗锁定", Toast.LENGTH_SHORT).show();
            }
            reconcileGeometry();
            if (!expanded && !menuOpen) {
                tucked = false;
                applyBubbleVisual();
                scheduleAutoTuck();
            }
            return START_NOT_STICKY;
        }
        try {
            Notification notice = notification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTICE, notice);
            }
            createOverlay();
            running = true;
        } catch (RuntimeException error) {
            android.util.Log.e("AniimoOverlay", "Unable to start floating map", error);
            Toast.makeText(this, "无法开启浮窗，请确认“显示在其他应用上层”权限", Toast.LENGTH_LONG).show();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "浮动地图", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("浮窗使用中，可随时解锁、收起或关闭");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
        int immutable = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Intent settingsIntent = new Intent(this, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent settings = PendingIntent.getActivity(this, 0, settingsIntent, immutable);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, OverlayService.class).setAction(STOP), immutable);
        PendingIntent collapse = PendingIntent.getService(this, 2, new Intent(this, OverlayService.class).setAction(COLLAPSE), immutable);
        PendingIntent unlock = PendingIntent.getService(this, 3, new Intent(this, OverlayService.class).setAction(UNLOCK), immutable);
        return new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("伊莫摸蛋助手已开启")
            .setContentText("点击打开设置")
            .setContentIntent(settings)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(new Notification.Action.Builder(null, "解锁", unlock).build())
            .addAction(new Notification.Action.Builder(null, "收起", collapse).build())
            .addAction(new Notification.Action.Builder(null, "关闭", stop).build())
            .build();
    }

    private int dp(float value) {
        return Ui.dp(this, value);
    }

    private int bubbleSize() {
        return dp(50);
    }

    private void createOverlay() {
        android.view.Display display = getSystemService(android.hardware.display.DisplayManager.class)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY);
        if (display == null) throw new IllegalStateException("No display for floating map");
        visual = createDisplayContext(display);
        if (Build.VERSION.SDK_INT >= 30) {
            visual = visual.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        }
        currentDark = Ui.isDark(this);
        visual = new android.view.ContextThemeWrapper(visual, currentDark ? R.style.AppTheme_Dark : R.style.AppTheme_Light);
        wm = visual.getSystemService(WindowManager.class);
        locked = false;

        root = new FrameLayout(visual) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                if (menuOpen && ev.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                    closeMenu();
                    return true;
                }
                return super.dispatchTouchEvent(ev);
            }
        };
        root.setBackgroundColor(Color.TRANSPARENT);

        bubble = new ImageButton(visual);
        bubble.setImageResource(R.drawable.generated_app_icon);
        bubble.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bubble.setBackground(null);
        bubble.setPadding(0, 0, 0, 0);
        bubble.setContentDescription("伊莫摸蛋助手悬浮球，点击打开菜单，拖动可移动");
        bubble.setFocusable(true);
        bubble.setOnClickListener(v -> openMenu());
        installDrag();
        root.addView(bubble, new FrameLayout.LayoutParams(bubbleSize(), bubbleSize()));

        final int menuTouchSlop = ViewConfiguration.get(visual).getScaledTouchSlop();
        menuBar = new LinearLayout(visual) {
            float downRawX, downRawY;
            int origX, origY;
            boolean dragging;

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = ev.getRawX();
                        downRawY = ev.getRawY();
                        origX = params.x;
                        origY = params.y;
                        dragging = false;
                        return false;
                    case MotionEvent.ACTION_MOVE:
                        if (!dragging && Math.hypot(ev.getRawX() - downRawX, ev.getRawY() - downRawY) > menuTouchSlop) {
                            dragging = true;
                            return true;
                        }
                        return false;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        dragging = false;
                        return false;
                    default:
                        return false;
                }
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = Math.round(ev.getRawX() - downRawX);
                        int dy = Math.round(ev.getRawY() - downRawY);
                        if (!dragging && Math.hypot(dx, dy) > menuTouchSlop) {
                            dragging = true;
                        }
                        if (dragging) {
                            OverlayGeometry.Box next = OverlayGeometry.clampBox(
                                safe, origX + dx, origY + dy,
                                params.width, params.height, params.width, params.height
                            );
                            applyBox(next, true);
                            int sz = bubbleSize();
                            int bx = menuOnLeft ? next.x : (next.x + next.width - sz);
                            int by = next.y + (next.height - sz) / 2;
                            buttonBox = OverlayGeometry.bubble(safe, sz, bx, by);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dragging) {
                            dragging = false;
                            savePosition();
                        } else if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            performClick();
                        }
                        return true;
                    default:
                        return true;
                }
            }

            @Override
            public boolean performClick() {
                return super.performClick();
            }
        };
        menuBar.setOrientation(LinearLayout.HORIZONTAL);
        menuBar.setGravity(Gravity.CENTER_VERTICAL);
        Ui.Palette initP = Ui.palette(visual);
        menuBar.setBackground(Ui.background(visual, initP.pillBg, initP.pillBorder, 23));
        menuBar.setPadding(dp(3), dp(2), dp(3), dp(2));
        menuBar.setVisibility(View.GONE);
        root.addView(menuBar, new FrameLayout.LayoutParams(-1, -1));

        panel = new MapPanel(visual, this::collapse, this::toggleLock);
        panel.setTrackToggle(this::toggleTracking);
        panel.onPickingChanged(p -> {
            picking = p;
            if (expanded && !locked && animation == null) {
                params.alpha = currentExpandedAlpha();
                layoutExpanded();
            }
            syncOverlayRectForCapture();
        });
        panel.setWindowController(new MapPanel.WindowController() {
            @Override
            public void onMoveStart() {
                dragOrigin = expandedBox != null ? expandedBox : panelBox();
            }

            @Override
            public void onMoveBy(int dx, int dy) {
                if (!expanded || locked || animation != null || dragOrigin == null) return;
                OverlayGeometry.Box bounds = picking ? safe : panelBounds();
                int minW = picking ? minPickerWidth() : minPanelWidth();
                int minH = picking ? minPickerHeight() : minPanelHeight();
                expandedBox = OverlayGeometry.clampBox(
                    bounds, dragOrigin.x + dx, dragOrigin.y + dy,
                    dragOrigin.width, dragOrigin.height, minW, minH
                );
                applyBox(expandedBox, true);
            }

            @Override
            public void onMoveEnd() {
                if (expandedBox != null) {
                    if (picking) savePickerBox(expandedBox);
                    else savePanelBox(expandedBox);
                }
                dragOrigin = null;
            }

            @Override
            public void onResizeStart() {
                dragOrigin = expandedBox != null ? expandedBox : panelBox();
            }

            @Override
            public void onResizeBy(int dw, int dh) {
                if (!expanded || locked || animation != null || dragOrigin == null) return;
                OverlayGeometry.Box bounds = picking ? safe : panelBounds();
                int minW = picking ? minPickerWidth() : minPanelWidth();
                int minH = picking ? minPickerHeight() : minPanelHeight();
                int maxW = Math.max(minW, bounds.x + bounds.width - dragOrigin.x);
                int maxH = Math.max(minH, bounds.y + bounds.height - dragOrigin.y);
                int w = OverlayGeometry.clamp(dragOrigin.width + dw, Math.min(minW, maxW), maxW);
                int h = OverlayGeometry.clamp(dragOrigin.height + dh, Math.min(minH, maxH), maxH);
                expandedBox = OverlayGeometry.clampBox(bounds, dragOrigin.x, dragOrigin.y, w, h, minW, minH);
                applyBox(expandedBox, true);
            }

            @Override
            public void onResizeEnd() {
                if (expandedBox != null) {
                    if (picking) savePickerBox(expandedBox);
                    else savePanelBox(expandedBox);
                }
                dragOrigin = null;
            }
        });
        panel.setVisibility(View.GONE);
        root.addView(panel, new FrameLayout.LayoutParams(-1, -1));

        params = new WindowManager.LayoutParams(
            bubbleSize(), bubbleSize(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.LEFT;
        params.setTitle("Aniimo floating map");
        params.windowAnimations = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (Build.VERSION.SDK_INT >= 30) params.setFitInsetsTypes(0);

        readSafeArea();
        buttonBox = readPosition();
        tucked = false;
        applyBubbleVisual(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                int nextVisTop = insets.getInsets(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
                if (nextVisTop != visibleTopInset) {
                    visibleTopInset = nextVisTop;
                    if (expanded && !picking && expandedBox != null && panel != null) {
                        main.post(() -> {
                            if (!destroyed && expanded && !picking && expandedBox != null && panel != null) {
                                int minTopTouchY = Math.max(dp(26), visibleTopInset);
                                panel.setTopControlInset(Math.max(0, minTopTouchY - expandedBox.y));
                            }
                        });
                    }
                }
            } else {
                OverlayGeometry.Box previous = safe;
                readSafeArea(insets);
                if (previous.x != safe.x || previous.y != safe.y || previous.width != safe.width || previous.height != safe.height) {
                    main.post(() -> {
                        if (!destroyed) reconcileGeometry();
                    });
                }
            }
            return insets;
        });
        wm.addView(root, params);
        root.requestApplyInsets();
        scheduleAutoTuck();

        prefs.registerOnSharedPreferenceChangeListener(settingsChange);
        LiveTrackingState.addListener(trackingListener);
        appOps = getSystemService(AppOpsManager.class);
        appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, getPackageName(), permissionChange);
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenState, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenState, filter);
        }
        receiverRegistered = true;
    }

    private void scheduleAutoTuck() {
        main.removeCallbacks(autoTuckRunnable);
        main.postDelayed(autoTuckRunnable, 1200);
    }

    private boolean isNearLeftEdge(OverlayGeometry.Box b) {
        return b.x <= safe.x + dp(32);
    }

    private boolean isNearRightEdge(OverlayGeometry.Box b) {
        return b.x + b.width >= safe.x + safe.width - dp(32);
    }

    private void maybeTuckBubble() {
        boolean snap = prefs.getBoolean("snap", true);
        if (isNearLeftEdge(buttonBox)) {
            tucked = true;
            tuckLeft = true;
            applyBubbleVisual();
        } else if (isNearRightEdge(buttonBox)) {
            tucked = true;
            tuckLeft = false;
            applyBubbleVisual();
        } else if (snap) {
            tucked = true;
            tuckLeft = OverlayGeometry.left(safe, buttonBox);
            int targetX = tuckLeft ? safe.x : safe.x + safe.width - buttonBox.width;
            buttonBox = OverlayGeometry.bubble(safe, bubbleSize(), targetX, buttonBox.y);
            savePosition();
            applyBubbleVisual();
        } else {
            tucked = false;
            applyBubbleVisual();
        }
    }

    private void applyBubbleVisual() {
        applyBubbleVisual(true);
    }

    private void applyBubbleVisual(boolean updateLayout) {
        if (bubble == null || root == null) return;
        int sz = bubbleSize();
        bubble.setBackground(null);
        bubble.setPadding(0, 0, 0, 0);
        bubble.setLayoutParams(new FrameLayout.LayoutParams(sz, sz));
        bubble.setRotation(0f);
        params.alpha = 1f;
        if (tucked) {
            int x = tuckLeft ? -Math.round(sz * 0.42f) : (screenWidth - Math.round(sz * 0.58f));
            int y = OverlayGeometry.clamp(buttonBox.y, safe.y, safe.y + safe.height - sz);
            // Keep natural tilt on the right edge; mirror horizontally on the left edge.
            bubble.setScaleX(tuckLeft ? -1f : 1f);
            bubble.setAlpha(0.84f);
            applyBox(new OverlayGeometry.Box(x, y, sz, sz), updateLayout);
        } else {
            bubble.setScaleX(1f);
            bubble.setAlpha(1f);
            applyBox(buttonBox, updateLayout);
        }
    }

    private void populateMenuBar(boolean onLeft) {
        menuBar.removeAllViews();
        ImageButton icon = new ImageButton(visual);
        icon.setImageResource(R.drawable.generated_app_icon);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setPadding(dp(5), dp(5), dp(5), dp(5));
        icon.setBackgroundColor(Color.TRANSPARENT);
        icon.setContentDescription("收起菜单");
        icon.setOnClickListener(v -> closeMenu());
        LinearLayout.LayoutParams iconP = new LinearLayout.LayoutParams(dp(42), dp(42));

        Button pickBtn = menuButton("选图", "选择地图");
        pickBtn.setOnClickListener(v -> expandFromMenu(true));

        Button mapBtn = menuButton("地图", "展开当前地图");
        mapBtn.setOnClickListener(v -> expandFromMenu(false));

        boolean trackingOn = LiveTrackingState.isActive();
        Ui.Palette p = Ui.palette(visual);
        Button trackMenuBtn = menuButton(trackingOn ? "追踪中" : "追踪", "开启或关闭实时识图追踪");
        trackMenuBtn.setTextColor(trackingOn ? p.activeGreen : p.text);
        trackMenuBtn.setOnClickListener(v -> {
            closeMenu();
            toggleTracking();
        });

        Button settingsBtn = menuButton("设置", "打开设置页面");
        settingsBtn.setOnClickListener(v -> {
            closeMenu();
            Intent intent = new Intent(this, SettingsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        });

        Button closeBtn = menuButton("关闭", "关闭悬浮窗");
        closeBtn.setTextColor(p.danger);
        closeBtn.setOnClickListener(v -> stopSelf());

        if (onLeft) {
            menuBar.addView(icon, iconP);
            menuBar.addView(pickBtn, menuBtnParams());
            menuBar.addView(mapBtn, menuBtnParams());
            menuBar.addView(trackMenuBtn, menuBtnParams());
            menuBar.addView(settingsBtn, menuBtnParams());
            menuBar.addView(closeBtn, menuBtnParams());
        } else {
            menuBar.addView(closeBtn, menuBtnParams());
            menuBar.addView(settingsBtn, menuBtnParams());
            menuBar.addView(trackMenuBtn, menuBtnParams());
            menuBar.addView(mapBtn, menuBtnParams());
            menuBar.addView(pickBtn, menuBtnParams());
            menuBar.addView(icon, iconP);
        }
    }

    private Button menuButton(String text, String description) {
        Button b = Ui.button(visual, text);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setTextColor(Ui.palette(visual).text);
        b.setTextSize(12);
        b.setMinHeight(dp(42));
        b.setMinimumHeight(dp(42));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setContentDescription(description);
        return b;
    }

    private void refreshOverlayTheme() {
        if (destroyed || visual == null) return;
        currentDark = Ui.isDark(this);
        visual.setTheme(currentDark ? R.style.AppTheme_Dark : R.style.AppTheme_Light);
        Ui.Palette p = Ui.palette(visual);
        if (menuBar != null) {
            menuBar.setBackground(Ui.background(visual, p.pillBg, p.pillBorder, 23));
            if (menuOpen) populateMenuBar(menuOnLeft);
        }
        if (panel != null) {
            panel.applyTheme();
        }
        if (locked) {
            showUnlockChip();
        }
    }

    private LinearLayout.LayoutParams menuBtnParams() {
        return new LinearLayout.LayoutParams(0, dp(42), 1f);
    }

    private void toggleTracking() {
        if (LiveTrackingState.isActive()) {
            CaptureService.stop(this);
        } else {
            try {
                startActivity(new Intent(this, CapturePermissionActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException error) {
                Toast.makeText(this, "无法发起录屏授权", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void syncOverlayRectForCapture() {
        if (expanded && !picking && params != null) {
            LiveTrackingState.setExpandedOverlayRect(
                new Rect(params.x, params.y, params.x + params.width, params.y + params.height));
        } else {
            LiveTrackingState.setExpandedOverlayRect(null);
        }
    }

    private OverlayGeometry.Box menuBox() {
        int menuW = Math.min(dp(298), safe.width);
        int menuH = dp(46);
        boolean onLeft = OverlayGeometry.left(safe, buttonBox);
        int x = onLeft ? buttonBox.x : (buttonBox.x + buttonBox.width - menuW);
        int y = buttonBox.y + (buttonBox.height - menuH) / 2;
        return OverlayGeometry.clampBox(safe, x, y, menuW, menuH, Math.min(dp(200), safe.width), menuH);
    }

    private void openMenu() {
        if (expanded || menuOpen || animation != null || destroyed) return;
        dismissPeek();
        main.removeCallbacks(autoTuckRunnable);
        menuOpen = true;
        tucked = false;
        boolean onLeft = OverlayGeometry.left(safe, buttonBox);
        menuOnLeft = onLeft;
        populateMenuBar(onLeft);
        bubble.setVisibility(View.GONE);
        menuBar.setVisibility(View.VISIBLE);
        params.flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        params.alpha = 1f;
        applyBox(menuBox(), true);
    }

    private void closeMenu() {
        if (!menuOpen) return;
        menuOpen = false;
        params.flags &= ~WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        menuBar.setVisibility(View.GONE);
        bubble.setVisibility(View.VISIBLE);
        if (isNearLeftEdge(buttonBox)) {
            tucked = true;
            tuckLeft = true;
        } else if (isNearRightEdge(buttonBox)) {
            tucked = true;
            tuckLeft = false;
        } else {
            tucked = false;
        }
        applyBubbleVisual();
    }

    private void expandFromMenu(boolean toPicker) {
        if (expanded || animation != null || destroyed) return;
        dismissPeek();
        main.removeCallbacks(autoTuckRunnable);
        menuOpen = false;
        tucked = false;
        params.flags &= ~WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        menuBar.setVisibility(View.GONE);
        bubble.setVisibility(View.GONE);
        expanded = true;
        picking = toPicker;
        if (toPicker) {
            panel.openPicker();
        } else {
            panel.showMap();
        }
        panel.reload();
        panel.setVisibility(View.VISIBLE);
        expandedBox = panelBox();
        panel.direction(OverlayGeometry.left(safe, buttonBox));
        params.alpha = currentExpandedAlpha();
        applyBox(expandedBox, true);
        animatePanel(expandedBox, true);
    }

    private void toggleLock() {
        setLocked(!locked);
    }

    private void setLocked(boolean enable) {
        if (root == null || destroyed || !expanded || animation != null) {
            if (!enable) clearLockState();
            return;
        }
        if (enable == locked) return;
        locked = enable;
        if (locked) {
            panel.setLockedUi(true);
            params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            params.alpha = panel.targetAlpha(true);
            updateRootLayout();
            showUnlockChip();
            updateLockedAutoHide(LiveTrackingState.get());
        } else {
            clearLockState();
        }
    }

    private void updateLockedAutoHide(LiveTrackingState.Snapshot s) {
        boolean wantHide = locked && expanded && !picking
            && s != null && s.captureActive && !s.standby && s.gameActive
            && prefs.getBoolean("lock_auto_hide", true);
        if (wantHide == lockedAutoHidden) return;
        lockedAutoHidden = wantHide;
        cancelHideAnim();
        if (params == null || root == null || !expanded) return;
        float fromAlpha = params.alpha;
        float toAlpha = wantHide ? 0f : currentExpandedAlpha();
        LiveTrackingState.notifyOverlayAlphaTransition(450L);
        if (!ValueAnimator.areAnimatorsEnabled() || Math.abs(fromAlpha - toAlpha) < 0.01f) {
            params.alpha = toAlpha;
            updateRootLayout();
            return;
        }
        hideAnim = ValueAnimator.ofFloat(fromAlpha, toAlpha);
        hideAnim.setDuration(wantHide ? 140L : 200L);
        hideAnim.addUpdateListener(a -> {
            if (destroyed || params == null || !expanded) return;
            params.alpha = (float) a.getAnimatedValue();
            updateRootLayout();
        });
        hideAnim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                hideAnim = null;
                LiveTrackingState.notifyOverlayAlphaTransition(250L);
            }
        });
        hideAnim.start();
    }

    private void cancelHideAnim() {
        if (hideAnim != null) {
            hideAnim.removeAllListeners();
            hideAnim.removeAllUpdateListeners();
            hideAnim.cancel();
            hideAnim = null;
        }
    }

    private void clearLockState() {
        cancelHideAnim();
        lockedAutoHidden = false;
        locked = false;
        removeUnlockChip();
        if (params != null) {
            params.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (expanded && panel != null) {
                params.alpha = panel.targetAlpha(false);
            }
            updateRootLayout();
        }
        if (panel != null) {
            panel.setLockedUi(false);
            panel.reload();
        }
    }

    private void showUnlockChip() {
        removeUnlockChip();
        int safePad = dp(8);
        int slop = ViewConfiguration.get(visual).getScaledTouchSlop();
        boolean isLand = screenWidth > screenHeight;
        int visualSize;
        int touchSize;
        int minX, maxX, minY, maxY, x, y;

        if (isLand) {
            int iconPx = Math.max(dp(20), Math.min(dp(34), Math.round(screenHeight * 0.045f)));
            visualSize = iconPx;
            touchSize = Math.max(dp(40), iconPx + dp(14));
            int cx = screenWidth - Math.round(screenHeight * 0.4044f);
            int cy = Math.round(screenHeight * 0.0559f);
            minX = 0;
            maxX = Math.max(0, screenWidth - touchSize);
            minY = 0;
            maxY = Math.max(0, screenHeight - touchSize);
            x = OverlayGeometry.clamp(cx - touchSize / 2, minX, maxX);
            y = OverlayGeometry.clamp(cy - touchSize / 2, minY, maxY);
        } else {
            touchSize = dp(40);
            visualSize = dp(28);
            minX = safe.x + safePad;
            maxX = Math.max(minX, safe.x + safe.width - touchSize - safePad);
            minY = safe.y + safePad;
            maxY = Math.max(minY, safe.y + safe.height - touchSize - safePad);
            OverlayGeometry.Box box = expandedBox != null ? expandedBox : panelBox();
            x = Math.max(minX, Math.min(maxX, box.x + box.width - touchSize - dp(4)));
            y = Math.max(minY, Math.min(maxY, box.y + dp(4)));
        }

        FrameLayout container = new FrameLayout(visual);
        container.setBackgroundColor(Color.TRANSPARENT);
        container.setClickable(true);
        container.setFocusable(true);
        container.setContentDescription("点击解除锁定，拖动可移动解锁按钮");

        LockIconView icon = new LockIconView(visual, true, true);
        icon.setClickable(false);
        icon.setFocusable(false);
        icon.setBackground(null);
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(visualSize, visualSize, Gravity.CENTER);
        container.addView(icon, ip);

        unlockParams = new WindowManager.LayoutParams(
            touchSize, touchSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        );
        unlockParams.gravity = Gravity.TOP | Gravity.LEFT;
        unlockParams.x = x;
        unlockParams.y = y;
        unlockParams.setTitle("Aniimo unlock chip");
        unlockParams.windowAnimations = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            unlockParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= 28) {
            unlockParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (Build.VERSION.SDK_INT >= 30) unlockParams.setFitInsetsTypes(0);

        container.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int origX, origY;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (unlockParams == null || unlockChip == null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        origX = unlockParams.x;
                        origY = unlockParams.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downX;
                        float dy = e.getRawY() - downY;
                        if (!moved && Math.hypot(dx, dy) > slop) moved = true;
                        if (moved) {
                            unlockParams.x = OverlayGeometry.clamp(origX + Math.round(dx), minX, maxX);
                            unlockParams.y = OverlayGeometry.clamp(origY + Math.round(dy), minY, maxY);
                            try {
                                wm.updateViewLayout(unlockChip, unlockParams);
                            } catch (RuntimeException ignored) {
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            v.performClick();
                            clearLockState();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                    default:
                        return true;
                }
            }
        });

        unlockChip = container;
        try {
            wm.addView(unlockChip, unlockParams);
        } catch (RuntimeException error) {
            android.util.Log.e("AniimoOverlay", "Unable to add unlock chip", error);
            unlockChip = null;
            unlockParams = null;
            clearLockState();
        }
    }

    private void removeUnlockChip() {
        if (unlockChip != null) {
            try {
                wm.removeViewImmediate(unlockChip);
            } catch (RuntimeException ignored) {
            }
            unlockChip = null;
            unlockParams = null;
        }
    }

    private void updateRootLayout() {
        if (root != null && root.isAttachedToWindow()) {
            try {
                wm.updateViewLayout(root, params);
            } catch (IllegalArgumentException | SecurityException error) {
                stopSelf();
            }
        }
    }

    private void readSafeArea() {
        readSafeArea(root == null ? null : root.getRootWindowInsets());
    }

    private void readSafeArea(WindowInsets legacyInsets) {
        int left = 0, top = 0, right, bottom;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics metrics = wm.getCurrentWindowMetrics();
            Rect bounds = metrics.getBounds();
            screenWidth = bounds.width();
            screenHeight = bounds.height();
            fullScreen = new OverlayGeometry.Box(bounds.left, bounds.top, bounds.width(), bounds.height());
            Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets visTop = metrics.getWindowInsets().getInsets(
                WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
            visibleTopInset = visTop.top;
            left = bounds.left + insets.left;
            top = bounds.top + insets.top;
            right = bounds.right - insets.right;
            bottom = bounds.bottom - insets.bottom;
            orientation = bounds.width() >= bounds.height() ? "landscape" : "portrait";
        } else {
            Point size = new Point();
            wm.getDefaultDisplay().getRealSize(size);
            screenWidth = size.x;
            screenHeight = size.y;
            fullScreen = new OverlayGeometry.Box(0, 0, size.x, size.y);
            right = size.x;
            bottom = size.y;
            orientation = size.x >= size.y ? "landscape" : "portrait";
            if (legacyInsets != null) {
                left = legacyInsets.getStableInsetLeft();
                top = legacyInsets.getStableInsetTop();
                right -= legacyInsets.getStableInsetRight();
                bottom -= legacyInsets.getStableInsetBottom();
                if (Build.VERSION.SDK_INT >= 28 && legacyInsets.getDisplayCutout() != null) {
                    android.view.DisplayCutout cutout = legacyInsets.getDisplayCutout();
                    left = Math.max(left, cutout.getSafeInsetLeft());
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.min(right, size.x - cutout.getSafeInsetRight());
                    bottom = Math.min(bottom, size.y - cutout.getSafeInsetBottom());
                }
            } else {
                top = dp(24);
                if (orientation.equals("landscape")) right -= dp(48);
                else bottom -= dp(48);
            }
            visibleTopInset = top;
        }
        int margin = dp(6);
        safe = new OverlayGeometry.Box(
            left + margin, top + margin,
            Math.max(bubbleSize(), right - left - 2 * margin),
            Math.max(bubbleSize(), bottom - top - 2 * margin)
        );
    }

    private OverlayGeometry.Box readPosition() {
        return OverlayGeometry.restore(safe, bubbleSize(),
            prefs.getFloat("position." + orientation + ".x", 0),
            prefs.getFloat("position." + orientation + ".y", .30f));
    }

    private void savePosition() {
        prefs.edit()
            .putFloat("position." + orientation + ".x", (buttonBox.x - safe.x) / (float) Math.max(1, safe.width - buttonBox.width))
            .putFloat("position." + orientation + ".y", (buttonBox.y - safe.y) / (float) Math.max(1, safe.height - buttonBox.height))
            .apply();
    }

    private void applyBox(OverlayGeometry.Box b, boolean update) {
        params.x = b.x;
        params.y = b.y;
        params.width = b.width;
        params.height = b.height;
        if (panel != null) {
            if (expanded && !picking) {
                int minTopTouchY = Math.max(dp(26), visibleTopInset);
                panel.setTopControlInset(Math.max(0, minTopTouchY - b.y));
            } else {
                panel.setTopControlInset(0);
            }
        }
        if (update) updateRootLayout();
        syncOverlayRectForCapture();
    }

    private float currentExpandedAlpha() {
        return picking ? 1f : panel.targetAlpha(locked);
    }

    private OverlayGeometry.Box panelBounds() {
        return fullScreen != null ? fullScreen : safe;
    }

    private int minPanelWidth() {
        return "landscape".equals(orientation) ? dp(220) : dp(180);
    }

    private int minPanelHeight() {
        return "landscape".equals(orientation) ? dp(140) : dp(160);
    }

    private int minPickerWidth() {
        return "landscape".equals(orientation) ? dp(320) : dp(260);
    }

    private int minPickerHeight() {
        return "landscape".equals(orientation) ? dp(210) : dp(260);
    }

    private OverlayGeometry.Box readPickerBox() {
        int defW, defH;
        if ("landscape".equals(orientation)) {
            defW = Math.min(dp(580), Math.round(safe.width * 0.82f));
            defH = Math.min(dp(360), Math.round(safe.height * 0.86f));
        } else {
            defW = Math.min(dp(360), Math.round(safe.width * 0.94f));
            defH = Math.min(dp(460), Math.round(safe.height * 0.65f));
        }
        String prefix = "picker." + orientation + ".";
        float nx = prefs.getFloat(prefix + "x", Float.NaN);
        float ny = prefs.getFloat(prefix + "y", Float.NaN);
        float nw = prefs.getFloat(prefix + "w", Float.NaN);
        float nh = prefs.getFloat(prefix + "h", Float.NaN);
        return OverlayGeometry.restorePanel(safe, nx, ny, nw, nh, defW, defH, minPickerWidth(), minPickerHeight());
    }

    private void savePickerBox(OverlayGeometry.Box b) {
        String prefix = "picker." + orientation + ".";
        prefs.edit()
            .putFloat(prefix + "x", (b.x - safe.x) / (float) Math.max(1, safe.width - b.width))
            .putFloat(prefix + "y", (b.y - safe.y) / (float) Math.max(1, safe.height - b.height))
            .putFloat(prefix + "w", b.width / (float) Math.max(1, safe.width))
            .putFloat(prefix + "h", b.height / (float) Math.max(1, safe.height))
            .apply();
    }

    private OverlayGeometry.Box readPanelBox() {
        OverlayGeometry.Box bounds = panelBounds();
        float ratio = Math.max(65, Math.min(130, prefs.getInt("size", 100))) / 100f;
        int defW, defH;
        if ("landscape".equals(orientation)) {
            defW = Math.round(Math.min(dp(560), Math.round(bounds.width * 0.70f)) * ratio);
            defH = Math.round(Math.min(dp(310), Math.round(bounds.height * 0.80f)) * ratio);
        } else {
            defW = Math.round(Math.min(dp(340), Math.round(bounds.width * 0.92f)) * ratio);
            defH = Math.round(Math.min(dp(340), Math.round(bounds.height * 0.50f)) * ratio);
        }
        String prefix = "panel." + orientation + ".";
        float nx = prefs.getFloat(prefix + "x", Float.NaN);
        float ny = prefs.getFloat(prefix + "y", Float.NaN);
        float nw = prefs.getFloat(prefix + "w", Float.NaN);
        float nh = prefs.getFloat(prefix + "h", Float.NaN);
        return OverlayGeometry.restorePanel(bounds, nx, ny, nw, nh, defW, defH, minPanelWidth(), minPanelHeight());
    }

    private void savePanelBox(OverlayGeometry.Box b) {
        OverlayGeometry.Box bounds = panelBounds();
        String prefix = "panel." + orientation + ".";
        prefs.edit()
            .putFloat(prefix + "x", (b.x - bounds.x) / (float) Math.max(1, bounds.width - b.width))
            .putFloat(prefix + "y", (b.y - bounds.y) / (float) Math.max(1, bounds.height - b.height))
            .putFloat(prefix + "w", b.width / (float) Math.max(1, bounds.width))
            .putFloat(prefix + "h", b.height / (float) Math.max(1, bounds.height))
            .apply();
    }

    private OverlayGeometry.Box panelBox() {
        return picking ? readPickerBox() : readPanelBox();
    }

    private void layoutExpanded() {
        expandedBox = panelBox();
        panel.direction(OverlayGeometry.left(safe, buttonBox));
        applyBox(expandedBox, true);
    }

    private void collapse() {
        if (!expanded || animation != null || destroyed) return;
        if (locked) clearLockState();
        animatePanel(new OverlayGeometry.Box(params.x, params.y, params.width, params.height), false);
    }

    private void animatePanel(OverlayGeometry.Box target, boolean opening) {
        float sx = buttonBox.width / (float) target.width;
        float sy = buttonBox.height / (float) target.height;
        float dx = buttonBox.x - target.x;
        float dy = buttonBox.y - target.y;
        params.alpha = currentExpandedAlpha();
        updateRootLayout();
        panel.setPivotX(0);
        panel.setPivotY(0);
        animation = ValueAnimator.ofFloat(opening ? 0 : 1, opening ? 1 : 0);
        animation.setDuration(ValueAnimator.areAnimatorsEnabled() ? (opening ? 220 : 170) : 0);
        animation.setInterpolator(new DecelerateInterpolator(2));
        animation.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            panel.setScaleX(sx + (1 - sx) * t);
            panel.setScaleY(sy + (1 - sy) * t);
            panel.setTranslationX(dx * (1 - t));
            panel.setTranslationY(dy * (1 - t));
            panel.setAlpha(t);
        });
        animation.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                animation = null;
                if (!opening) collapseImmediately();
                else resetTransform();
            }
        });
        animation.start();
    }

    private void cancelAnimation() {
        if (animation != null) {
            animation.removeAllListeners();
            animation.removeAllUpdateListeners();
            animation.cancel();
            animation = null;
        }
    }

    private void resetTransform() {
        panel.setScaleX(1);
        panel.setScaleY(1);
        panel.setTranslationX(0);
        panel.setTranslationY(0);
        panel.setAlpha(1f);
        if (expanded) {
            params.alpha = currentExpandedAlpha();
            updateRootLayout();
        } else {
            params.alpha = 1f;
        }
    }

    private void collapseImmediately() {
        if (root == null) return;
        dismissPeek();
        cancelHideAnim();
        lockedAutoHidden = false;
        cancelAnimation();
        clearLockState();
        expanded = false;
        picking = false;
        menuOpen = false;
        params.flags &= ~WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        expandedBox = null;
        dragOrigin = null;
        panel.setVisibility(View.GONE);
        menuBar.setVisibility(View.GONE);
        resetTransform();
        bubble.setVisibility(View.VISIBLE);
        maybeTuckBubble();
    }

    private void reconcileGeometry() {
        if (root == null || destroyed) return;
        cancelAnimation();
        String prevOrientation = orientation;
        readSafeArea();
        buttonBox = readPosition();
        if (expanded) {
            resetTransform();
            if (picking && !orientation.equals(prevOrientation)) {
                panel.refreshPickerLayout();
            }
            expandedBox = panelBox();
            panel.direction(OverlayGeometry.left(safe, buttonBox));
            panel.setVisibility(View.VISIBLE);
            bubble.setVisibility(View.GONE);
            menuBar.setVisibility(View.GONE);
            params.alpha = currentExpandedAlpha();
            applyBox(expandedBox, true);
            if (locked) {
                if ((params.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0) {
                    params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                    updateRootLayout();
                }
                showUnlockChip();
            }
        } else if (menuOpen) {
            boolean onLeft = OverlayGeometry.left(safe, buttonBox);
            menuOnLeft = onLeft;
            populateMenuBar(onLeft);
            menuBar.setVisibility(View.VISIBLE);
            bubble.setVisibility(View.GONE);
            applyBox(menuBox(), true);
        } else {
            panel.setVisibility(View.GONE);
            menuBar.setVisibility(View.GONE);
            bubble.setVisibility(View.VISIBLE);
            applyBubbleVisual();
        }
    }

    private void showPeek() {
        if (destroyed || expanded || menuOpen || peeking || wm == null || panel == null) return;
        peeking = true;
        if (bubble != null) {
            bubble.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }
        DungeonView pv = new DungeonView(visual);
        pv.setBackgroundColor(Color.TRANSPARENT);
        pv.reload();
        OverlayGeometry.Box box = readPanelBox();
        WindowManager.LayoutParams pp = new WindowManager.LayoutParams(
            box.width, box.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        );
        pp.gravity = Gravity.TOP | Gravity.LEFT;
        pp.x = box.x;
        pp.y = box.y;
        pp.alpha = panel.targetAlpha(false);
        pp.setTitle("Aniimo peek map");
        pp.windowAnimations = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            pp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= 28) {
            pp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (Build.VERSION.SDK_INT >= 30) pp.setFitInsetsTypes(0);
        peekView = pv;
        try {
            wm.addView(peekView, pp);
        } catch (RuntimeException error) {
            android.util.Log.e("AniimoOverlay", "Unable to show peek map", error);
            peekView = null;
            peeking = false;
        }
    }

    private void dismissPeek() {
        peeking = false;
        if (peekView != null) {
            try {
                wm.removeViewImmediate(peekView);
            } catch (RuntimeException ignored) {
            }
            peekView = null;
        }
    }

    private void installDrag() {
        int slop = ViewConfiguration.get(visual).getScaledTouchSlop();
        bubble.setOnTouchListener(new View.OnTouchListener() {
            float startX, startY;
            int bx, by;
            boolean moved, multi;
            final Runnable peekTimer = () -> {
                if (!moved && !multi && !expanded && !menuOpen && prefs.getBoolean("peek_enabled", true)) {
                    showPeek();
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (animation != null) return true;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        main.removeCallbacks(autoTuckRunnable);
                        startX = event.getRawX();
                        startY = event.getRawY();
                        bx = buttonBox.x;
                        by = buttonBox.y;
                        moved = false;
                        multi = false;
                        v.removeCallbacks(peekTimer);
                        v.postDelayed(peekTimer, 220L);
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        multi = true;
                        v.removeCallbacks(peekTimer);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (peeking) return true;
                        if (multi) return true;
                        float dx = event.getRawX() - startX, dy = event.getRawY() - startY;
                        if (Math.hypot(dx, dy) > slop) {
                            v.removeCallbacks(peekTimer);
                            if (!moved) {
                                moved = true;
                                if (tucked) {
                                    tucked = false;
                                    applyBubbleVisual(false);
                                }
                            }
                            buttonBox = OverlayGeometry.bubble(safe, bubbleSize(), bx + Math.round(dx), by + Math.round(dy));
                            applyBox(buttonBox, true);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.removeCallbacks(peekTimer);
                        if (peeking) {
                            dismissPeek();
                            return true;
                        }
                        if (moved) {
                            savePosition();
                            maybeTuckBubble();
                        } else if (!multi) {
                            v.performClick();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.removeCallbacks(peekTimer);
                        if (peeking) {
                            dismissPeek();
                            return true;
                        }
                        savePosition();
                        maybeTuckBubble();
                        return true;
                    default:
                        return true;
                }
            }
        });
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (root != null) {
            if (Ui.isDark(this) != currentDark) {
                refreshOverlayTheme();
            }
            main.removeCallbacks(rotateReconcile);
            main.post(rotateReconcile);
            main.postDelayed(rotateReconcile, 180);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (locked) {
            clearLockState();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        CaptureService.stop(this);
        LiveTrackingState.removeListener(trackingListener);
        LiveTrackingState.setExpandedOverlayRect(null);
        dismissPeek();
        cancelHideAnim();
        lockedAutoHidden = false;
        cancelAnimation();
        removeUnlockChip();
        main.removeCallbacksAndMessages(null);
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(settingsChange);
        if (appOps != null) appOps.stopWatchingMode(permissionChange);
        if (receiverRegistered) unregisterReceiver(screenState);
        if (root != null && root.isAttachedToWindow()) {
            try {
                wm.removeViewImmediate(root);
            } catch (IllegalArgumentException ignored) {
            }
        }
        root = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
