package local.aniimo.dungeonmap.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.widget.Toast;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;

/**
 * Foreground MediaProjection service (mediaProjection type) running offline screen analysis
 * at ~1.5 Hz on a dedicated background thread.
 *
 * Strictly follows Android 14+ (API 34-36) requirements:
 * 1. Call startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) BEFORE getMediaProjection().
 * 2. Register MediaProjection.Callback BEFORE createVirtualDisplay().
 */
public final class CaptureService extends Service {
    static final String ACTION_START = "local.aniimo.capture.START";
    static final String ACTION_STOP = "local.aniimo.capture.STOP";
    private static final String EXTRA_RESULT_CODE = "resultCode";
    private static final String EXTRA_RESULT_DATA = "resultData";

    private static final String CHANNEL = "vision-capture";
    private static final int CAPTURE_NOTICE = 42;
    private static final long MIN_INTERVAL_MS = 650L;
    private static final long STANDBY_INTERVAL_MS = 2500L;
    private static final long STANDBY_WAKE_COOLDOWN_MS = 6000L;
    private static final long TRANSITION_WINDOW_MS = 10000L;
    private static final float ROOM_VISIT_RADIUS_PX = 85f;
    private static final float SMOOTH_ALPHA = 0.55f;
    private static final int MATCH_END_CONFIRM_FRAMES = 2;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private HandlerThread visionThread;
    private Handler visionHandler;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private VisionMatcher matcher;
    private DynamicRouter router;
    private final HudReader hudReader = new HudReader();

    private enum Phase { STANDBY_WORLD, OUTER_ISLAND, IN_DUNGEON }

    private int capW, capH, realW, realH;
    private int[] pixelBuf;
    private volatile boolean stopping = false;
    private volatile long lastProcessedMs = 0L;
    private Phase phase = Phase.STANDBY_WORLD;
    private boolean standbyMode = true;
    private long standbyEnteredAtMs = 0L;
    private int sessionDungeonMapId = -1;
    private boolean sawTransition = false;
    private long transitionWindowUntilMs = 0L;
    private int outerConfirmStreak = 0;
    private int outerBigMapStreak = 0;
    private int dungeonConfirmStreak = 0;
    private int dungeonStableFrames = 0;
    private long noMinimapSinceMs = 0L;

    // Tracking session state (vision thread only)
    private int matchedMapId = -1;
    private boolean mapLockedByVision = false;
    private boolean hasPosition = false;
    private float playerX = 0f, playerY = 0f, headingDeg = 0f, lastNcc = 0f;
    private int lowNccStreak = 0;
    private int candidateMiniMapId = -1;
    private int candidateMiniStreak = 0;
    private long framesReceived = 0L;
    private long lastDiagLogMs = 0L;
    private String lastDiagStage = "init";
    private String lastLoggedStage = "";
    private boolean lastOverlayOverMini = false;
    private boolean lastTrackGlobal = false;
    private float lastAnchorX = -1f, lastAnchorY = -1f;
    private int matchEndStreak = 0;
    private long lastGoodTrackMs = 0L;
    private VisionMatcher.MinimapPatch prevMiniPatch = null;
    private long prevMiniPatchMs = 0L;
    private final java.util.ArrayList<Float> trailPoints = new java.util.ArrayList<>();
    private volatile boolean manualRelocateRequested = false;
    private final Set<Integer> visitedRooms = new HashSet<>();
    private boolean keyUsed = false;
    private int lastRemainSec = -1;
    private long lastRemainAtMs = 0L;
    private int lastTideSec = -1;
    private long lastTideAtMs = 0L;
    private int lastCoins = 0;
    private int lastCoinGoal = 300000;
    private DynamicRouter.Plan lastPlan = null;

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            mainHandler.post(() -> {
                if (!stopping) {
                    Toast.makeText(CaptureService.this, "屏幕识别已停止", Toast.LENGTH_SHORT).show();
                    stopSelf();
                }
            });
        }

        @Override
        public void onCapturedContentResize(int width, int height) {
            if (Build.VERSION.SDK_INT >= 34 && !stopping && width > 0 && height > 0) {
                Handler h = visionHandler;
                if (h != null) {
                    h.post(() -> resizeVirtualDisplayIfNeeded(width, height));
                }
            }
        }
    };

    private void resizeVirtualDisplayIfNeeded(int width, int height) {
        if (stopping || virtualDisplay == null || projection == null || width <= height) return;
        int nextW = Math.max(320, width / 2);
        int nextH = Math.max(180, height / 2);
        if (Math.abs(nextW - capW) < 4 && Math.abs(nextH - capH) < 4) return;
        realW = width;
        realH = height;
        capW = nextW;
        capH = nextH;
        pixelBuf = new int[capW * capH];
        ImageReader oldReader = imageReader;
        try {
            imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, visionHandler);
            virtualDisplay.resize(capW, capH, Math.max(120, getResources().getDisplayMetrics().densityDpi / 2));
            virtualDisplay.setSurface(imageReader.getSurface());
            android.util.Log.i("AniimoCapture", "Resized capture surface to " + capW + "x" + capH);
        } catch (RuntimeException error) {
            android.util.Log.w("AniimoCapture", "VirtualDisplay resize failed", error);
        } finally {
            if (oldReader != null && oldReader != imageReader) {
                try {
                    oldReader.close();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    static void start(Context ctx, int resultCode, Intent data) {
        Intent intent = new Intent(ctx, CaptureService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data);
        ctx.startForegroundService(intent);
    }

    static void stop(Context ctx) {
        if (!LiveTrackingState.isActive()) return;
        ctx.startService(new Intent(ctx, CaptureService.class).setAction(ACTION_STOP));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = MapRepository.prefs(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action) || intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        // Step 1 (Android 14+): MUST promote to foreground with mediaProjection type BEFORE getMediaProjection().
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(CAPTURE_NOTICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(CAPTURE_NOTICE, n);
            }
        } catch (RuntimeException error) {
            android.util.Log.e("AniimoCapture", "startForeground failed", error);
            Toast.makeText(this, "无法开启屏幕识别服务", Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent resultData = getParcelableExtraCompat(intent, EXTRA_RESULT_DATA);
        if (resultCode == 0 || resultData == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        releaseCaptureResources();
        stopping = false;

        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            if (mpm == null) throw new IllegalStateException("No MediaProjectionManager");
            projection = mpm.getMediaProjection(resultCode, resultData);
            if (projection == null) throw new IllegalStateException("getMediaProjection returned null");

            visionThread = new HandlerThread("AniimoVision");
            visionThread.start();
            visionHandler = new Handler(visionThread.getLooper());

            // Step 2 (Android 14+): MUST register callback BEFORE createVirtualDisplay().
            projection.registerCallback(projectionCallback, visionHandler);

            computeCaptureSize();
            imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, visionHandler);

            DisplayMetrics dm = getResources().getDisplayMetrics();
            virtualDisplay = projection.createVirtualDisplay(
                    "AniimoVisionCapture",
                    capW, capH, Math.max(120, dm.densityDpi / 2),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(), null, visionHandler
            );

            matchedMapId = -1;
            mapLockedByVision = false;
            framesReceived = 0L;
            lastDiagLogMs = 0L;
            lastDiagStage = "waiting";
            lastLoggedStage = "";
            matchEndStreak = 0;
            lastGoodTrackMs = 0L;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            trailPoints.clear();
            manualRelocateRequested = false;
            phase = Phase.STANDBY_WORLD;
            standbyMode = true;
            standbyEnteredAtMs = 0L;
            lastProcessedMs = 0L;
            sessionDungeonMapId = -1;
            sawTransition = false;
            transitionWindowUntilMs = 0L;
            outerConfirmStreak = 0;
            outerBigMapStreak = 0;
            dungeonConfirmStreak = 0;
            dungeonStableFrames = 0;
            noMinimapSinceMs = 0L;
            LiveTrackingState.setForceReplanCallback(() -> {
                Handler h = visionHandler;
                if (h != null && !stopping) {
                    h.post(this::replanAndPublish);
                }
            });
            LiveTrackingState.setManualMapCallback(mapId -> {
                Handler h = visionHandler;
                if (h != null && !stopping) {
                    h.post(() -> applyMatchedMap(mapId, false, true, SystemClock.elapsedRealtime()));
                }
            });
            LiveTrackingState.setRelocateCallback(() -> {
                manualRelocateRequested = true;
            });
            LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                    true, -1, false, 0f, 0f, 0f, 0f,
                    -1, -1, 0, 300000, false, false, null, null,
                    "待机中·进入摸蛋玩法自动识别", false, true
            ));
            Toast.makeText(this, "实时识图追踪已开启", Toast.LENGTH_SHORT).show();
        } catch (RuntimeException error) {
            android.util.Log.e("AniimoCapture", "Unable to start MediaProjection", error);
            Toast.makeText(this, "录屏识别启动失败，请重试授权", Toast.LENGTH_LONG).show();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private static Intent getParcelableExtraCompat(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(key, Intent.class);
        }
        return intent.getParcelableExtra(key);
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "实时识图追踪", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("仅在本地分析游戏画面以自动匹配地图和定位，不上传任何数据");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);

        int imm = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stopIntent = PendingIntent.getService(
                this, 21, new Intent(this, CaptureService.class).setAction(ACTION_STOP), imm);
        PendingIntent settingsIntent = PendingIntent.getActivity(
                this, 22, new Intent(this, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), imm);

        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("实时识图追踪运行中")
                .setContentText("仅本地识别小地图与大地图，不保存/上传截图")
                .setContentIntent(settingsIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(null, "停止追踪", stopIntent).build())
                .build();
    }

    private void computeCaptureSize() {
        WindowManager wm = getSystemService(WindowManager.class);
        Point size = new Point();
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = wm.getMaximumWindowMetrics().getBounds();
            size.set(b.width(), b.height());
        } else {
            Display d = wm.getDefaultDisplay();
            d.getRealSize(size);
        }
        realW = Math.max(size.x, size.y);
        realH = Math.min(size.x, size.y);
        capW = Math.max(320, realW / 2);
        capH = Math.max(180, realH / 2);
        pixelBuf = new int[capW * capH];
    }

    private InputStream openGeneratedAsset(String name) throws java.io.IOException {
        try {
            return getAssets().open("generated/" + name);
        } catch (java.io.IOException primary) {
            return getAssets().open("generated/" + name + ".gz");
        }
    }

    private void ensureEnginesLoaded() {
        if (matcher != null && router != null) return;
        try {
            if (matcher == null) {
                MapRepository repo = MapRepository.get(this);
                try (InputStream in = openGeneratedAsset("match_grids.bin")) {
                    matcher = VisionMatcher.loadFromStream(in, repo.maps);
                }
            }
            if (router == null) {
                try (InputStream in = openGeneratedAsset("nav.json")) {
                    router = DynamicRouter.loadFromStream(in);
                }
            }
            android.util.Log.i("AniimoCapture", "Loaded vision matcher & nav router");
        } catch (Exception error) {
            android.util.Log.e("AniimoCapture", "Failed loading vision/nav assets", error);
            publishCurrent(false, "识图数据加载失败");
        }
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || stopping) return;
            long now = SystemClock.elapsedRealtime();
            long interval = (phase == Phase.STANDBY_WORLD && lastProcessedMs > 0L) ? STANDBY_INTERVAL_MS : MIN_INTERVAL_MS;
            if (now - lastProcessedMs < interval) return;
            lastProcessedMs = now;

            int w = image.getWidth();
            int h = image.getHeight();
            framesReceived++;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            if (pixelBuf == null || pixelBuf.length < w * h) {
                pixelBuf = new int[w * h];
            }
            byte[] rowBytes = new byte[rowStride];
            for (int y = 0; y < h; y++) {
                buf.position(y * rowStride);
                int toCopy = Math.min(rowStride, buf.remaining());
                buf.get(rowBytes, 0, toCopy);
                int dst = y * w;
                for (int x = 0; x < w; x++) {
                    int off = x * pixelStride;
                    int r = rowBytes[off] & 0xff;
                    int g = rowBytes[off + 1] & 0xff;
                    int b = rowBytes[off + 2] & 0xff;
                    pixelBuf[dst + x] = 0xff000000 | (r << 16) | (g << 8) | b;
                }
            }
            // Trim uniform pure-black letterbox/pillarbox borders (common when capturing portrait-locked VirtualDisplay)
            int x0 = 0, x1 = w - 1, y0 = 0, y1 = h - 1;
            int sampleStep = Math.max(4, Math.min(w, h) / 48);
            while (y0 < y1 && isBlackRow(pixelBuf, w, y0, sampleStep)) y0++;
            while (y1 > y0 && isBlackRow(pixelBuf, w, y1, sampleStep)) y1--;
            while (x0 < x1 && isBlackCol(pixelBuf, w, h, x0, y0, y1, sampleStep)) x0++;
            while (x1 > x0 && isBlackCol(pixelBuf, w, h, x1, y0, y1, sampleStep)) x1--;
            int activeW = x1 - x0 + 1;
            int activeH = y1 - y0 + 1;
            if (activeW <= activeH || activeH < 180) {
                if (phase == Phase.STANDBY_WORLD) return;
                matchEndStreak = 0;
                lastDiagStage = "portrait(" + activeW + "x" + activeH + ")";
                maybeLogDiag(now);
                publishCurrent(false, "请横屏进入游戏");
                return;
            }
            int[] useBuf = pixelBuf;
            if (x0 > 2 || y0 > 2 || x1 < w - 3 || y1 < h - 3) {
                useBuf = new int[activeW * activeH];
                for (int y = 0; y < activeH; y++) {
                    System.arraycopy(pixelBuf, (y0 + y) * w + x0, useBuf, y * activeW, activeW);
                }
            }
            if (phase == Phase.STANDBY_WORLD) {
                if (standbyEnteredAtMs > 0L && now - standbyEnteredAtMs < STANDBY_WAKE_COOLDOWN_MS) return;
                ensureEnginesLoaded();
                if (matcher == null || router == null) return;
                if (matcher.detectMatchEndScreen(useBuf, activeW, activeH)) return;

                if (matcher.detectGrabEggLoadingScreen(useBuf, activeW, activeH)) {
                    phase = Phase.OUTER_ISLAND;
                    standbyMode = false;
                    sawTransition = true;
                    transitionWindowUntilMs = now + TRANSITION_WINDOW_MS;
                    outerConfirmStreak = 0;
                    outerBigMapStreak = 0;
                    dungeonConfirmStreak = 0;
                    dungeonStableFrames = 0;
                    noMinimapSinceMs = now;
                    lastDiagStage = "wake_loading";
                    maybeLogDiag(now);
                    publishCurrent(false, "正在进入摸蛋玩法…");
                    mainHandler.post(() -> Toast.makeText(
                            CaptureService.this, "检测到摸蛋读条，已就绪", Toast.LENGTH_SHORT).show());
                    return;
                }
                if (matcher.matchBigMap(useBuf, activeW, activeH) != null) {
                    phase = Phase.IN_DUNGEON;
                    standbyMode = false;
                    sawTransition = false;
                    transitionWindowUntilMs = 0L;
                    outerConfirmStreak = 0;
                    outerBigMapStreak = 0;
                    dungeonConfirmStreak = 0;
                    dungeonStableFrames = 0;
                    processFrame(useBuf, activeW, activeH, now);
                    return;
                }
                if (matcher.detectEggHeistModeHud(useBuf, activeW, activeH)) {
                    VisionMatcher.MinimapAnchor a = matcher.locateMinimap(useBuf, activeW, activeH);
                    // Require the circular gameplay minimap so post-match bag/loot screens never wake standby.
                    if (a == null) return;
                    VisionMatcher.MinimapZone z = matcher.classifyMinimapZone(useBuf, activeW, activeH, a.cx, a.cy);
                    standbyMode = false;
                    sawTransition = false;
                    transitionWindowUntilMs = 0L;
                    outerConfirmStreak = 0;
                    outerBigMapStreak = 0;
                    dungeonConfirmStreak = 0;
                    dungeonStableFrames = 0;
                    if (z == VisionMatcher.MinimapZone.DUNGEON) {
                        phase = Phase.IN_DUNGEON;
                        processFrame(useBuf, activeW, activeH, now);
                    } else {
                        phase = Phase.OUTER_ISLAND;
                        lastDiagStage = "wake_outer";
                        maybeLogDiag(now);
                        publishCurrent(false, "外岛中·进地宫后自动开启地图");
                    }
                }
                return;
            }
            processFrame(useBuf, activeW, activeH, now);
        } catch (RuntimeException error) {
            android.util.Log.w("AniimoCapture", "Frame processing error", error);
        } finally {
            if (image != null) {
                try {
                    image.close();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private static boolean isBlackRow(int[] argb, int w, int y, int step) {
        int row = y * w;
        for (int x = 0; x < w; x += step) {
            int px = argb[row + x];
            if (((px >> 16) & 0xff) >= 8 || ((px >> 8) & 0xff) >= 8 || (px & 0xff) >= 8) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBlackCol(int[] argb, int w, int h, int x, int y0, int y1, int step) {
        for (int y = y0; y <= y1; y += step) {
            int px = argb[y * w + x];
            if (((px >> 16) & 0xff) >= 8 || ((px >> 8) & 0xff) >= 8 || (px & 0xff) >= 8) {
                return false;
            }
        }
        return true;
    }

    private void maybeLogDiag(long nowMs) {
        boolean stageChanged = !lastDiagStage.equals(lastLoggedStage);
        long minGap = stageChanged ? 1500L : 5000L;
        if (nowMs - lastDiagLogMs >= minGap) {
            lastDiagLogMs = nowMs;
            lastLoggedStage = lastDiagStage;
            android.util.Log.i("AniimoCapture", "frames=" + framesReceived
                    + " cap=" + capW + "x" + capH
                    + " phase=" + phase
                    + " stage=" + lastDiagStage
                    + " locked=" + mapLockedByVision
                    + " map=" + matchedMapId
                    + " sess=" + sessionDungeonMapId
                    + " anchor=(" + Math.round(lastAnchorX) + "," + Math.round(lastAnchorY) + ")"
                    + " pos=(" + Math.round(playerX) + "," + Math.round(playerY) + ")"
                    + " global=" + lastTrackGlobal
                    + " overMini=" + lastOverlayOverMini
                    + " ncc=" + String.format(java.util.Locale.US, "%.2f", lastNcc));
        }
    }

    private void processFrame(int[] argb, int w, int h, long nowMs) {
        ensureEnginesLoaded();
        if (matcher == null || router == null) return;

        // Step A0a: Stop/standby ONLY on the end-of-match settlement screen (探险成功 / 探险失败).
        if (matcher.detectMatchEndScreen(argb, w, h)) {
            matchEndStreak++;
            lastDiagStage = "match_end:" + matchEndStreak;
            maybeLogDiag(nowMs);
            if (matchEndStreak >= MATCH_END_CONFIRM_FRAMES) {
                handleMatchEnded(nowMs);
            }
            return;
        }
        matchEndStreak = 0;

        // Step A0b: GrabEgg loading screen signals outer<->dungeon scene transition.
        if (matcher.detectGrabEggLoadingScreen(argb, w, h)) {
            sawTransition = true;
            transitionWindowUntilMs = nowMs + TRANSITION_WINDOW_MS;
            outerConfirmStreak = 0;
            outerBigMapStreak = 0;
            dungeonConfirmStreak = 0;
            dungeonStableFrames = 0;
            prevMiniPatch = null;
            noMinimapSinceMs = nowMs;
            lastDiagStage = "loading_grabegg";
            maybeLogDiag(nowMs);
            publishCurrent(false, "切换场景读条中…");
            return;
        }

        // Branch 1: OUTER_ISLAND — never run 22-map dungeon matching or position tracking here.
        if (phase == Phase.OUTER_ISLAND) {
            VisionMatcher.BigMapResult bigMatch = matcher.matchBigMap(argb, w, h);
            if (bigMatch != null) {
                phase = Phase.IN_DUNGEON;
                sawTransition = false;
                transitionWindowUntilMs = 0L;
                dungeonConfirmStreak = 0;
                dungeonStableFrames = 0;
                outerConfirmStreak = 0;
                outerBigMapStreak = 0;
                lastDiagStage = "bigmap:" + bigMatch.mapId;
                maybeLogDiag(nowMs);
                applyMatchedMap(bigMatch.mapId, true, false, nowMs);
                return;
            }
            VisionMatcher.MinimapAnchor oa = matcher.locateMinimap(argb, w, h);
            if (oa == null) {
                tickClocks(nowMs);
                if (noMinimapSinceMs == 0L) noMinimapSinceMs = nowMs;
                if (VisionMatcher.frameRgbStd(argb, w, h, Math.max(2, h / 120)) < 22f) {
                    sawTransition = true;
                    transitionWindowUntilMs = nowMs + TRANSITION_WINDOW_MS;
                }
                lastDiagStage = "outer_no_mini";
                maybeLogDiag(nowMs);
                publishCurrent(false, sessionDungeonMapId > 0
                        ? ("外岛中·再次进地宫自动恢复 " + sessionDungeonMapId)
                        : "外岛中·进地宫后自动开启地图");
                return;
            }
            noMinimapSinceMs = 0L;
            VisionMatcher.MinimapZone oz = matcher.classifyMinimapZone(argb, w, h, oa.cx, oa.cy);
            if (oz == VisionMatcher.MinimapZone.DUNGEON) {
                dungeonConfirmStreak++;
                outerConfirmStreak = 0;
                boolean inTrans = sawTransition || nowMs <= transitionWindowUntilMs;
                boolean confirmed = inTrans
                        ? (dungeonConfirmStreak >= 2)
                        : (dungeonConfirmStreak >= 3 && matcher.detectEggHeistModeHud(argb, w, h));
                if (confirmed) {
                    enterDungeonFromOuter(nowMs);
                    // Fall through immediately to IN_DUNGEON logic on this frame!
                } else {
                    lastDiagStage = "outer_to_dg:" + dungeonConfirmStreak;
                    maybeLogDiag(nowMs);
                    publishCurrent(false, "确认进入地宫中…");
                    return;
                }
            } else {
                dungeonConfirmStreak = 0;
                lastDiagStage = "outer_island";
                maybeLogDiag(nowMs);
                publishCurrent(false, sessionDungeonMapId > 0
                        ? ("外岛中·再次进地宫自动恢复 " + sessionDungeonMapId)
                        : "外岛中·进地宫后自动开启地图");
                return;
            }
        }

        // Branch 2: IN_DUNGEON — require 2 consecutive outer-island big map frames to exit.
        if (matcher.detectOuterIslandBigMap(argb, w, h)) {
            outerBigMapStreak++;
            if (outerBigMapStreak >= 2) {
                enterOuterIsland(nowMs);
                return;
            }
            lastDiagStage = "outer_big:" + outerBigMapStreak;
            maybeLogDiag(nowMs);
            return;
        }
        outerBigMapStreak = 0;

        // Compute exclusion rectangle for our own expanded overlay in capture coords.
        Rect overlayRect = LiveTrackingState.getExpandedOverlayRect();
        int exX0 = 0, exY0 = 0, exX1 = 0, exY1 = 0;
        float cover = 0f;
        if (overlayRect != null && realW > 0 && realH > 0) {
            cover = (Math.max(0, overlayRect.width()) * (float) Math.max(0, overlayRect.height()))
                    / Math.max(1f, realW * (float) realH);
            float sx = w / (float) realW;
            float sy = h / (float) realH;
            exX0 = Math.round(overlayRect.left * sx);
            exY0 = Math.round(overlayRect.top * sy);
            exX1 = Math.round(overlayRect.right * sx);
            exY1 = Math.round(overlayRect.bottom * sy);
        }

        // Step A: Primary — Dungeon big-map auto-matching (near-100% accuracy even under 99% fog).
        // Run ONLY before a map is locked for this run; once locked, never switch maps mid-run.
        // Wide transparent overlays cover >50% of screen area; excluding them starves matchBigMap.
        if (!mapLockedByVision || !matcher.hasMap(matchedMapId)) {
            VisionMatcher.BigMapResult bigMatch;
            if (overlayRect != null && cover <= 0.50f) {
                bigMatch = matcher.matchBigMap(argb, w, h, exX0, exY0, exX1, exY1);
                if (bigMatch == null) {
                    bigMatch = matcher.matchBigMap(argb, w, h);
                }
            } else {
                bigMatch = matcher.matchBigMap(argb, w, h);
            }
            if (bigMatch != null) {
                lastDiagStage = "bigmap:" + bigMatch.mapId;
                lastTrackGlobal = false;
                maybeLogDiag(nowMs);
                applyMatchedMap(bigMatch.mapId, true, false, nowMs);
                return;
            }
        }

        // Step B: Track whether the expanded overlay bounding box overlaps the top-left minimap.
        // Do NOT early-return here: the floating map overlay is transparent so the minimap
        // arrow is usually still clearly visible underneath.
        boolean overlayOverMini = overlayRect != null
                && Rect.intersects(overlayRect, new Rect(0, 0, Math.round(realW * 0.24f), Math.round(realH * 0.32f)));
        lastOverlayOverMini = overlayOverMini;

        // Step C: Locate top-left North-Up circular minimap & player arrow heading.
        VisionMatcher.MinimapAnchor anchor = matcher.locateMinimap(argb, w, h);
        if (anchor == null) {
            tickClocks(nowMs);
            if (noMinimapSinceMs == 0L) noMinimapSinceMs = nowMs;
            if (nowMs - noMinimapSinceMs >= 700L
                    && VisionMatcher.frameRgbStd(argb, w, h, Math.max(2, h / 120)) < 22f) {
                sawTransition = true;
                transitionWindowUntilMs = nowMs + TRANSITION_WINDOW_MS;
                dungeonStableFrames = 0;
            }
            lastAnchorX = -1f;
            lastAnchorY = -1f;
            lastTrackGlobal = false;
            if (overlayOverMini) {
                lastDiagStage = "occluded";
                maybeLogDiag(nowMs);
                publishCurrent(true, "请移开左上角小地图");
            } else {
                lastDiagStage = "no_minimap";
                maybeLogDiag(nowMs);
                publishCurrent(false, mapLockedByVision
                        ? ("已识别地宫 " + matchedMapId + " · 等待小地图")
                        : "识图中（已收帧）· 打开大地图或进地宫");
            }
            return;
        }
        noMinimapSinceMs = 0L;
        lastAnchorX = anchor.cx;
        lastAnchorY = anchor.cy;
        headingDeg = anchor.headingDeg;

        // Only allow IN_DUNGEON -> OUTER_ISLAND via minimap immediately after a real scene
        // transition (loading screen or >=700ms dark cut). Prevents green VFX/overlays from ping-ponging!
        VisionMatcher.MinimapZone curZone = matcher.classifyMinimapZone(argb, w, h, anchor.cx, anchor.cy);
        boolean inTransitionWindow = sawTransition || nowMs <= transitionWindowUntilMs;
        if (inTransitionWindow && curZone == VisionMatcher.MinimapZone.OUTER_ISLAND) {
            outerConfirmStreak++;
            dungeonStableFrames = 0;
            if (outerConfirmStreak >= 2) {
                enterOuterIsland(nowMs);
                return;
            }
        } else if (curZone == VisionMatcher.MinimapZone.DUNGEON) {
            outerConfirmStreak = 0;
            dungeonStableFrames++;
            if (dungeonStableFrames >= 2) {
                sawTransition = false;
                transitionWindowUntilMs = 0L;
            }
        } else {
            outerConfirmStreak = 0;
        }

        // Read HUD timer / tide / shell coins (fallback smoothly to monotonic countdown).
        HudReader.Reading hud = hudReader.read(argb, w, h, anchor.cx, anchor.cy);
        if (hud.remainSec >= 0) {
            lastRemainSec = hud.remainSec;
            lastRemainAtMs = nowMs;
        } else if (lastRemainSec > 0 && lastRemainAtMs > 0) {
            int elapsed = (int) ((nowMs - lastRemainAtMs) / 1000L);
            if (elapsed > 0) {
                lastRemainSec = Math.max(0, lastRemainSec - elapsed);
                lastRemainAtMs += elapsed * 1000L;
            }
        }
        if (hud.tideSec >= 0) {
            lastTideSec = hud.tideSec;
            lastTideAtMs = nowMs;
        } else if (lastTideSec > 0 && lastTideAtMs > 0) {
            int elapsed = (int) ((nowMs - lastTideAtMs) / 1000L);
            if (elapsed > 0) {
                lastTideSec = Math.max(0, lastTideSec - elapsed);
                lastTideAtMs += elapsed * 1000L;
            }
        }
        if (hud.coins >= 0) {
            lastCoins = hud.coins;
        }
        if (hud.coinGoal > 0) {
            lastCoinGoal = hud.coinGoal;
        }

        // If map not yet locked by vision, match from minimap entrance.
        if (!mapLockedByVision || !matcher.hasMap(matchedMapId)) {
            VisionMatcher.MinimapMatchResult miniMatch = matcher.matchMinimapEntrance(argb, w, h, anchor.cx, anchor.cy);
            if (miniMatch != null) {
                boolean strongSingleFrame = miniMatch.ncc >= 0.76f && miniMatch.margin >= 0.10f;
                if (miniMatch.mapId == candidateMiniMapId) {
                    candidateMiniStreak++;
                } else {
                    candidateMiniMapId = miniMatch.mapId;
                    candidateMiniStreak = 1;
                }
                if (strongSingleFrame || candidateMiniStreak >= 2) {
                    applyMatchedMap(miniMatch.mapId, false, false, nowMs);
                    playerX = miniMatch.mapX;
                    playerY = miniMatch.mapY;
                    hasPosition = true;
                    lastNcc = miniMatch.ncc;
                    lastTrackGlobal = false;
                    lowNccStreak = 0;
                    prevMiniPatch = VisionMatcher.sampleMinimapPatch(argb, w, h, anchor.cx, anchor.cy);
                    prevMiniPatchMs = nowMs;
                    recordTrailPoint(playerX, playerY);
                    lastDiagStage = "mini_lock:" + miniMatch.mapId;
                    maybeLogDiag(nowMs);
                    checkVisitedRooms();
                    replanAndPublish();
                    return;
                }
            }
            lastDiagStage = "searching_map";
            maybeLogDiag(nowMs);
            publishCurrent(false, "识图中（已收帧）· 打开大地图即可秒匹配");
            return;
        }

        // Initialize position near entrance on first track frame after big-map match.
        if (!hasPosition) {
            DynamicRouter.NavGraph g = router.graph(matchedMapId);
            if (g != null && g.entNode >= 0) {
                playerX = g.nodeX(g.entNode);
                playerY = g.nodeY(g.entNode);
            }
        }

        VisionMatcher.TrackResult tr = null;
        if (!hasPosition) {
            // Try BOTH entrance and exit portals first (handles front/back re-entry in 1 frame);
            // if weak (< 0.65), run one initial global search.
            VisionMatcher.MapGrid mg = matcher.grid(matchedMapId);
            if (mg != null) {
                VisionMatcher.TrackResult trEnt = matcher.trackMinimap(
                        matchedMapId, argb, w, h, anchor.cx, anchor.cy, mg.entranceX, mg.entranceY, 96f, false);
                VisionMatcher.TrackResult trExt = matcher.trackMinimap(
                        matchedMapId, argb, w, h, anchor.cx, anchor.cy, mg.exitX, mg.exitY, 96f, false);
                tr = (trEnt != null && (trExt == null || trEnt.ncc >= trExt.ncc)) ? trEnt : trExt;
            } else {
                tr = matcher.trackMinimap(matchedMapId, argb, w, h, anchor.cx, anchor.cy, playerX, playerY, 96f, false);
            }
            if (tr == null || tr.ncc < 0.65f) {
                VisionMatcher.TrackResult gtr = matcher.trackMinimap(
                        matchedMapId, argb, w, h, anchor.cx, anchor.cy, -1f, -1f, 96f, true);
                if (gtr != null && (tr == null || gtr.ncc > tr.ncc)) {
                    tr = gtr;
                }
            }
            if (tr != null && (tr.global || tr.ncc >= 0.42f)) {
                playerX = tr.mapX;
                playerY = tr.mapY;
                hasPosition = true;
                lastGoodTrackMs = nowMs;
                lastNcc = tr.ncc;
                lastTrackGlobal = tr.global;
                lowNccStreak = 0;
                prevMiniPatch = VisionMatcher.sampleMinimapPatch(argb, w, h, anchor.cx, anchor.cy);
                prevMiniPatchMs = nowMs;
                recordTrailPoint(playerX, playerY);
                lastDiagStage = (tr.global ? "init_g:" : "init:") + matchedMapId;
                maybeLogDiag(nowMs);
                checkVisitedRooms();
                replanAndPublish();
            } else {
                lowNccStreak++;
                float bestWeak = tr != null ? tr.ncc : 0f;
                lastNcc = bestWeak;
                lastTrackGlobal = tr != null && tr.global;
                lastDiagStage = "init_weak";
                maybeLogDiag(nowMs);
                publishCurrent(overlayOverMini && lowNccStreak >= 3,
                        "已识别地宫 " + matchedMapId + " · 定位中…");
            }
            return;
        }

        // Manual one-shot global relocation triggered ONLY by long-pressing ◎
        if (manualRelocateRequested) {
            manualRelocateRequested = false;
            tr = matcher.trackMinimap(matchedMapId, argb, w, h, anchor.cx, anchor.cy, -1f, -1f, 96f, true);
            if (tr != null && tr.ncc >= 0.48f) {
                playerX = tr.mapX;
                playerY = tr.mapY;
                lastGoodTrackMs = nowMs;
                lastNcc = tr.ncc;
                lastTrackGlobal = true;
                lowNccStreak = 0;
                prevMiniPatch = VisionMatcher.sampleMinimapPatch(argb, w, h, anchor.cx, anchor.cy);
                prevMiniPatchMs = nowMs;
                trailPoints.clear();
                recordTrailPoint(playerX, playerY);
                lastDiagStage = "relocate:" + matchedMapId;
                maybeLogDiag(nowMs);
                checkVisitedRooms();
                replanAndPublish();
                mainHandler.post(() -> Toast.makeText(
                        CaptureService.this, "已重定位到当前位置", Toast.LENGTH_SHORT).show());
            } else {
                mainHandler.post(() -> Toast.makeText(
                        CaptureService.this, "暂未匹配到明确路口，请移动后长按 ◎ 重试", Toast.LENGTH_SHORT).show());
            }
            return;
        }

        // Visual odometry between consecutive North-Up minimap frames
        VisionMatcher.MinimapPatch currPatch = VisionMatcher.sampleMinimapPatch(argb, w, h, anchor.cx, anchor.cy);
        VisionMatcher.OdomResult odom = null;
        if (prevMiniPatch != null && currPatch != null && (nowMs - prevMiniPatchMs) <= 2200L) {
            odom = VisionMatcher.estimateMinimapDisplacement(prevMiniPatch, currPatch);
        }
        boolean hasOdom = odom != null && odom.ncc >= 0.60f && odom.validPairs >= 240;
        if (currPatch != null) {
            prevMiniPatch = currPatch;
            prevMiniPatchMs = nowMs;
        }

        // Strictly local floor-connected tracking around current trajectory (no automatic global jumps!)
        float dtSec = lastGoodTrackMs > 0L
                ? Math.max(0.5f, Math.min(6.0f, (nowMs - lastGoodTrackMs) / 1000f))
                : 1.0f;
        float maxWalkPx = Math.min(184f, 44f + 46f * dtSec);
        float predX = hasOdom ? (playerX + odom.dxMap) : playerX;
        float predY = hasOdom ? (playerY + odom.dyMap) : playerY;

        tr = matcher.trackMinimapConnected(
                matchedMapId, argb, w, h, anchor.cx, anchor.cy,
                playerX, playerY, predX, predY, hasOdom, maxWalkPx);
        if (tr != null && tr.ncc >= 0.40f) {
            float alpha = (hasOdom && Math.hypot(tr.mapX - predX, tr.mapY - predY) <= 28f) ? 0.72f : SMOOTH_ALPHA;
            playerX = playerX * (1f - alpha) + tr.mapX * alpha;
            playerY = playerY * (1f - alpha) + tr.mapY * alpha;
            lastGoodTrackMs = nowMs;
            lastNcc = tr.ncc;
            lastTrackGlobal = false;
            lowNccStreak = 0;
            recordTrailPoint(playerX, playerY);
            lastDiagStage = (hasOdom ? "track_o:" : "tracking:") + matchedMapId;
            maybeLogDiag(nowMs);
            checkVisitedRooms();
            replanAndPublish();
            return;
        }

        // Dead-reckoning step when map match is temporarily ambiguous (e.g. identical corridor/room)
        if (hasOdom && odom.ncc >= 0.72f && Math.hypot(odom.dxMap, odom.dyMap) <= 52f
                && matcher.isFloor(matchedMapId, predX, predY)) {
            playerX = predX;
            playerY = predY;
            lastGoodTrackMs = nowMs;
            lastNcc = odom.ncc;
            lastTrackGlobal = false;
            lowNccStreak = Math.min(lowNccStreak + 1, 10);
            recordTrailPoint(playerX, playerY);
            lastDiagStage = "odom_dr:" + matchedMapId;
            maybeLogDiag(nowMs);
            checkVisitedRooms();
            replanAndPublish();
            return;
        }

        // Hold position without ever triggering automatic global teleportation.
        lowNccStreak++;
        float bestWeak = tr != null ? tr.ncc : 0f;
        lastNcc = bestWeak;
        lastTrackGlobal = false;
        lastDiagStage = "hold_local";
        maybeLogDiag(nowMs);
        if (overlayOverMini && lowNccStreak >= 3) {
            publishCurrent(true, "小地图可能被遮挡，请微调浮窗");
        } else {
            publishCurrent(false, "局部锁定中(长按 ◎ 可全图重定位)");
        }
    }

    private void enterDungeonFromOuter(long nowMs) {
        phase = Phase.IN_DUNGEON;
        sawTransition = false;
        transitionWindowUntilMs = 0L;
        dungeonConfirmStreak = 0;
        dungeonStableFrames = 0;
        outerConfirmStreak = 0;
        outerBigMapStreak = 0;
        noMinimapSinceMs = 0L;
        if (sessionDungeonMapId > 0 && matcher != null && matcher.hasMap(sessionDungeonMapId)) {
            matchedMapId = sessionDungeonMapId;
            mapLockedByVision = true;
            hasPosition = false;
            lowNccStreak = 0;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            trailPoints.clear();
            manualRelocateRequested = false;
            prefs.edit().putInt("map", sessionDungeonMapId).apply();
            final int rid = sessionDungeonMapId;
            mainHandler.post(() -> {
                if (OverlayService.isRunning()) {
                    try {
                        startService(new Intent(CaptureService.this, OverlayService.class)
                                .setAction(OverlayService.EXPAND_MAP));
                    } catch (RuntimeException ignored) {
                    }
                }
                Toast.makeText(CaptureService.this, "已返回地宫 " + rid + "，恢复定位", Toast.LENGTH_SHORT).show();
            });
        } else {
            mapLockedByVision = false;
            hasPosition = false;
            matchedMapId = -1;
            lowNccStreak = 0;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            trailPoints.clear();
            manualRelocateRequested = false;
        }
    }

    private void enterOuterIsland(long nowMs) {
        phase = Phase.OUTER_ISLAND;
        standbyMode = false;
        hasPosition = false;
        prevMiniPatch = null;
        prevMiniPatchMs = 0L;
        trailPoints.clear();
        lowNccStreak = 0;
        sawTransition = false;
        transitionWindowUntilMs = 0L;
        outerConfirmStreak = 0;
        outerBigMapStreak = 0;
        dungeonConfirmStreak = 0;
        dungeonStableFrames = 0;
        noMinimapSinceMs = 0L;
        manualRelocateRequested = false;
        // Intentionally preserve sessionDungeonMapId and visitedRooms for multi-trip egg carrying!
        lastDiagStage = "to_outer";
        maybeLogDiag(nowMs);
        LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                true, sessionDungeonMapId, false, 0f, 0f, 0f, 0f,
                lastRemainSec, lastTideSec, lastCoins, lastCoinGoal,
                LiveTrackingState.isForceExtract(), false, lastPlan, visitedRooms,
                sessionDungeonMapId > 0
                        ? ("外岛中·再次进地宫自动恢复 " + sessionDungeonMapId)
                        : "外岛中·进地宫后自动开启地图",
                false, false, null
        ));
        mainHandler.post(() -> {
            if (OverlayService.isRunning()) {
                try {
                    startService(new Intent(CaptureService.this, OverlayService.class)
                            .setAction(OverlayService.COLLAPSE));
                } catch (RuntimeException ignored) {
                }
            }
            Toast.makeText(CaptureService.this, "已回到外岛，地图已自动收起", Toast.LENGTH_SHORT).show();
        });
    }

    private void handleMatchEnded(long nowMs) {
        boolean keepStandby = prefs.getBoolean("tracking.standby_on_exit", true);
        if (keepStandby) {
            phase = Phase.STANDBY_WORLD;
            standbyMode = true;
            standbyEnteredAtMs = nowMs;
            sessionDungeonMapId = -1;
            sawTransition = false;
            transitionWindowUntilMs = 0L;
            outerConfirmStreak = 0;
            outerBigMapStreak = 0;
            dungeonConfirmStreak = 0;
            dungeonStableFrames = 0;
            noMinimapSinceMs = 0L;
            matchEndStreak = 0;
            mapLockedByVision = false;
            hasPosition = false;
            matchedMapId = -1;
            lastPlan = null;
            visitedRooms.clear();
            keyUsed = false;
            lowNccStreak = 0;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            trailPoints.clear();
            manualRelocateRequested = false;
            android.util.Log.i("AniimoCapture", "Detected match settlement screen — collapsing map and entering standby");
            LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                    true, -1, false, 0f, 0f, 0f, 0f,
                    -1, -1, 0, 300000, false, false, null, null,
                    "待机中·下局进入摸蛋自动恢复", false, true
            ));
            mainHandler.post(() -> {
                if (OverlayService.isRunning()) {
                    try {
                        startService(new Intent(CaptureService.this, OverlayService.class)
                                .setAction(OverlayService.COLLAPSE));
                    } catch (RuntimeException ignored) {
                    }
                }
                Toast.makeText(CaptureService.this,
                        "检测到本局结算，地图已关闭并转入待机（下局免重复授权）", Toast.LENGTH_SHORT).show();
            });
            return;
        }
        if (stopping) return;
        stopping = true;
        android.util.Log.i("AniimoCapture", "Detected match settlement screen — auto-stopping tracking and collapsing map");
        mainHandler.post(() -> {
            if (OverlayService.isRunning()) {
                try {
                    startService(new Intent(CaptureService.this, OverlayService.class)
                            .setAction(OverlayService.COLLAPSE));
                } catch (RuntimeException ignored) {
                }
            }
            Toast.makeText(CaptureService.this, "检测到本局结算，已停止追踪并关闭地图", Toast.LENGTH_SHORT).show();
            stopSelf();
        });
    }

    private void tickClocks(long nowMs) {
        if (lastRemainSec > 0 && lastRemainAtMs > 0) {
            int elapsed = (int) ((nowMs - lastRemainAtMs) / 1000L);
            if (elapsed > 0) {
                lastRemainSec = Math.max(0, lastRemainSec - elapsed);
                lastRemainAtMs += elapsed * 1000L;
            }
        }
        if (lastTideSec > 0 && lastTideAtMs > 0) {
            int elapsed = (int) ((nowMs - lastTideAtMs) / 1000L);
            if (elapsed > 0) {
                lastTideSec = Math.max(0, lastTideSec - elapsed);
                lastTideAtMs += elapsed * 1000L;
            }
        }
    }

    private void applyMatchedMap(int mapId, boolean fromBigMap, boolean fromManual, long nowMs) {
        if (!fromManual && mapLockedByVision && matcher != null && matcher.hasMap(matchedMapId)) {
            return;
        }
        boolean newlyLocked = !mapLockedByVision;
        boolean changed = (mapId != matchedMapId);
        phase = Phase.IN_DUNGEON;
        standbyMode = false;
        sawTransition = false;
        transitionWindowUntilMs = 0L;
        outerConfirmStreak = 0;
        outerBigMapStreak = 0;
        dungeonConfirmStreak = 0;
        dungeonStableFrames = 0;
        noMinimapSinceMs = 0L;
        mapLockedByVision = true;
        sessionDungeonMapId = mapId;
        if (fromManual || changed || newlyLocked) {
            matchedMapId = mapId;
            if (!fromManual) {
                prefs.edit().putInt("map", mapId).apply();
            }
            visitedRooms.clear();
            keyUsed = false;
            hasPosition = false;
            lowNccStreak = 0;
            lastGoodTrackMs = 0L;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            trailPoints.clear();
            manualRelocateRequested = false;
            matchEndStreak = 0;
            standbyEnteredAtMs = 0L;
            candidateMiniMapId = -1;
            candidateMiniStreak = 0;
            lastPlan = null;
            lastCoins = 0;
            if (fromBigMap) {
                lastRemainSec = 900;
                lastRemainAtMs = nowMs;
            }
            LiveTrackingState.resetRunForMap(mapId);
            final String msg = fromManual
                    ? ("已锁定追踪地宫 " + mapId)
                    : ("已自动识别地宫 " + mapId);
            mainHandler.post(() -> {
                if (!fromManual && OverlayService.isRunning()) {
                    try {
                        startService(new Intent(CaptureService.this, OverlayService.class)
                                .setAction(OverlayService.EXPAND_MAP));
                    } catch (RuntimeException ignored) {
                    }
                }
                Toast.makeText(CaptureService.this, msg, Toast.LENGTH_SHORT).show();
            });
        } else if (fromBigMap && !hasPosition) {
            publishCurrent(false, "已识别地宫 " + mapId + " · 等待小地图定位");
        }
    }

    private void checkVisitedRooms() {
        if (router == null || !hasPosition) return;
        DynamicRouter.NavGraph g = router.graph(matchedMapId);
        if (g == null) return;
        for (DynamicRouter.NavRoom r : g.rooms) {
            if (visitedRooms.contains(r.id)) continue;
            float dist = (float) Math.hypot(playerX - r.x, playerY - r.y);
            if (dist <= ROOM_VISIT_RADIUS_PX) {
                visitedRooms.add(r.id);
                if (r.keys > 0) keyUsed = true;
            }
        }
    }

    private void replanAndPublish() {
        if (router != null && hasPosition && matcher != null && matcher.hasMap(matchedMapId)) {
            int outerBackSec = Math.max(20, Math.min(120, prefs.getInt("outer_back_sec", 55)));
            lastPlan = router.replan(
                    matchedMapId, playerX, playerY, visitedRooms, keyUsed,
                    lastRemainSec, lastTideSec, lastCoins, lastCoinGoal,
                    outerBackSec, LiveTrackingState.isForceExtract()
            );
        }
        String hint = lastPlan != null ? lastPlan.summary : ("已定位地宫 " + matchedMapId);
        publishCurrent(false, hint);
    }

    private void recordTrailPoint(float mx, float my) {
        int n = trailPoints.size();
        if (n >= 2) {
            float lx = trailPoints.get(n - 2);
            float ly = trailPoints.get(n - 1);
            if (Math.hypot(mx - lx, my - ly) < 18.0) return;
        }
        trailPoints.add(mx);
        trailPoints.add(my);
        while (trailPoints.size() > 240) {
            trailPoints.remove(0);
            trailPoints.remove(0);
        }
    }

    private float[] trailArray() {
        int n = trailPoints.size();
        if (n < 4) return null;
        float[] out = new float[n];
        for (int i = 0; i < n; i++) out[i] = trailPoints.get(i);
        return out;
    }

    private void publishCurrent(boolean occluded, String hint) {
        LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                true, matchedMapId, hasPosition, playerX, playerY, headingDeg, lastNcc,
                lastRemainSec, lastTideSec, lastCoins, lastCoinGoal,
                LiveTrackingState.isForceExtract(), occluded, lastPlan, visitedRooms, hint,
                false, standbyMode, trailArray()
        ));
    }

    private void releaseCaptureResources() {
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (RuntimeException ignored) {
            }
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try {
                imageReader.close();
            } catch (RuntimeException ignored) {
            }
            imageReader = null;
        }
        if (projection != null) {
            try {
                projection.unregisterCallback(projectionCallback);
            } catch (RuntimeException ignored) {
            }
            try {
                projection.stop();
            } catch (RuntimeException ignored) {
            }
            projection = null;
        }
        if (visionThread != null) {
            visionThread.quitSafely();
            visionThread = null;
            visionHandler = null;
        }
    }

    @Override
    public void onDestroy() {
        stopping = true;
        releaseCaptureResources();
        LiveTrackingState.markStopped();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
