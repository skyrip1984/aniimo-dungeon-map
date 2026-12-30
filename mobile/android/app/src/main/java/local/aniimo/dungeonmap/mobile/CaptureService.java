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

    static final int OUTER_ISLAND_ID = 3005;
    private static final String CHANNEL = "vision-capture";
    private static final int CAPTURE_NOTICE = 42;
    private static final long MIN_INTERVAL_MS = 650L;
    private static final long STANDBY_INTERVAL_MS = 2500L;
    private static final long STANDBY_WAKE_COOLDOWN_MS = 6000L;
    private static final long TRANSITION_WINDOW_MS = 15000L;
    private static final long OUTER_SETTLE_GRACE_MS = 4000L;
    private static final float ROOM_VISIT_RADIUS_PX = 85f;
    private static final float SMOOTH_ALPHA = 0.55f;
    private static final int MATCH_END_CONFIRM_FRAMES = 2;
    private static final int OPEN_WORLD_EXIT_FRAMES = 6;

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
    private Phase transitionFromPhase = Phase.STANDBY_WORLD;
    private boolean standbyMode = true;
    private long standbyEnteredAtMs = 0L;
    private int sessionDungeonMapId = -1;
    private boolean sawTransition = false;
    private long transitionWindowUntilMs = 0L;
    private int outerConfirmStreak = 0;
    private int outerBigMapStreak = 0;
    private int outerStayConfirmStreak = 0;
    private int outerInDgConfirmStreak = 0;
    private int outerRescueStreak = 0;
    private int outerMissStreak = 0;
    private int dungeonConfirmStreak = 0;
    private int dungeonStableFrames = 0;
    private int weakTrackStreak = 0;
    private int nonHeistMinimapStreak = 0;
    private int lastRawRemainSec = -1;
    private long noMinimapSinceMs = 0L;
    private int outerAreaId = -1;
    private int sessionOuterAreaId = -1;
    private int candidateOuterAreaId = -1;
    private int candidateOuterStreak = 0;
    private float lastDungeonX = -1f, lastDungeonY = -1f;
    private long lastDungeonLeftAtMs = 0L;
    private long outerEnteredAtMs = 0L;
    private boolean hasOuterPosition = false;
    private float outerX = 0f, outerY = 0f;
    private final java.util.ArrayList<Float> outerTrailPoints = new java.util.ArrayList<>();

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
            transitionFromPhase = Phase.STANDBY_WORLD;
            standbyMode = true;
            standbyEnteredAtMs = 0L;
            lastProcessedMs = 0L;
            sessionDungeonMapId = -1;
            sawTransition = false;
            transitionWindowUntilMs = 0L;
            outerConfirmStreak = 0;
            outerBigMapStreak = 0;
            outerStayConfirmStreak = 0;
            outerInDgConfirmStreak = 0;
            outerRescueStreak = 0;
            outerMissStreak = 0;
            dungeonConfirmStreak = 0;
            dungeonStableFrames = 0;
            weakTrackStreak = 0;
            nonHeistMinimapStreak = 0;
            lastRawRemainSec = -1;
            noMinimapSinceMs = 0L;
            outerAreaId = -1;
            sessionOuterAreaId = -1;
            candidateOuterAreaId = -1;
            candidateOuterStreak = 0;
            lastDungeonX = -1f;
            lastDungeonY = -1f;
            lastDungeonLeftAtMs = 0L;
            outerEnteredAtMs = 0L;
            hasOuterPosition = false;
            outerX = 0f;
            outerY = 0f;
            outerTrailPoints.clear();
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
                try (InputStream in = openGeneratedAsset("outer_grid.bin")) {
                    matcher.setOuterGrid(VisionMatcher.loadOuterGrid(in));
                } catch (Exception outerErr) {
                    android.util.Log.w("AniimoCapture", "Outer grid not loaded", outerErr);
                }
            }
            if (router == null) {
                try (InputStream in = openGeneratedAsset("nav.json")) {
                    router = DynamicRouter.loadFromStream(in);
                }
            }
            android.util.Log.i("AniimoCapture", "Loaded vision matcher (outer=" + matcher.hasOuterGrid() + ") & nav router");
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
                    transitionFromPhase = Phase.STANDBY_WORLD;
                    phase = Phase.OUTER_ISLAND;
                    standbyMode = false;
                    sawTransition = true;
                    transitionWindowUntilMs = now + TRANSITION_WINDOW_MS;
                    resetTransitionStreaks();
                    noMinimapSinceMs = now;
                    lastDiagStage = "wake_loading";
                    maybeLogDiag(now);
                    publishCurrent(false, "正在进入摸蛋玩法…");
                    mainHandler.post(() -> Toast.makeText(
                            CaptureService.this, "检测到摸蛋读条，已就绪", Toast.LENGTH_SHORT).show());
                    return;
                }
                VisionMatcher.BigMapResult dgBig = matcher.matchBigMap(useBuf, activeW, activeH);
                if (dgBig != null) {
                    phase = Phase.IN_DUNGEON;
                    standbyMode = false;
                    sawTransition = false;
                    transitionWindowUntilMs = 0L;
                    resetTransitionStreaks();
                    applyMatchedMap(dgBig.mapId, true, false, now);
                    return;
                }
                VisionMatcher.OuterMatchResult outerBig = matcher.matchOuterIslandBigMap(useBuf, activeW, activeH);
                if (outerBig != null) {
                    sessionOuterAreaId = outerBig.areaId;
                    enterOuterIsland(now, outerBig, true, true);
                    return;
                }
                boolean hudMatch = matcher.detectEggHeistModeHud(useBuf, activeW, activeH);
                VisionMatcher.MinimapAnchor a = matcher.locateMinimap(useBuf, activeW, activeH);
                if (a == null) return;
                if (!hudMatch) {
                    if (matcher.scoreEggHeistExitDoor(useBuf, activeW, activeH) >= 0.62f) {
                        HudReader.Reading r = hudReader.read(useBuf, activeW, activeH, a.cx, a.cy);
                        hudMatch = r.remainSec >= 0;
                    }
                }
                if (!hudMatch) return;

                VisionMatcher.OuterMatchResult outer = matcher.matchOuterIslandAtDoors(
                        useBuf, activeW, activeH, a.cx, a.cy, false);
                if (outer == null) {
                    outer = matcher.matchOuterIslandMinimap(
                            useBuf, activeW, activeH, a.cx, a.cy, -1f, -1f, false);
                }
                VisionMatcher.MinimapMatchResult dg = matcher.matchMinimapEntrance(
                        useBuf, activeW, activeH, a.cx, a.cy);
                standbyMode = false;
                sawTransition = false;
                transitionWindowUntilMs = 0L;
                resetTransitionStreaks();
                if (outer != null && (dg == null || outer.rgbNcc >= dg.ncc)) {
                    if (outer.rgbNcc >= 0.74f && outer.mad <= 17.5f) {
                        sessionOuterAreaId = outer.areaId;
                    }
                    enterOuterIsland(now, outer, true, true);
                } else if (dg != null) {
                    phase = Phase.IN_DUNGEON;
                    applyMatchedMap(dg.mapId, false, false, now);
                    playerX = dg.mapX;
                    playerY = dg.mapY;
                    hasPosition = true;
                    lastNcc = dg.ncc;
                    recordTrailPoint(playerX, playerY);
                    checkVisitedRooms();
                    replanAndPublish();
                } else {
                    phase = Phase.OUTER_ISLAND;
                    matchedMapId = -1;
                    hasOuterPosition = false;
                    lastDiagStage = "wake_wait_zone";
                    maybeLogDiag(now);
                    publishCurrent(false, "玩法内·识别外岛或地宫中…");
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

        // Step A0a: Stop/standby on the end-of-match settlement screen (探险成功 / 探险失败).
        if (matcher.detectMatchEndScreen(argb, w, h)) {
            matchEndStreak++;
            int needEnd = (sawTransition && nowMs <= transitionWindowUntilMs) ? 1 : MATCH_END_CONFIRM_FRAMES;
            lastDiagStage = "match_end:" + matchEndStreak;
            maybeLogDiag(nowMs);
            if (matchEndStreak >= needEnd) {
                handleMatchEnded(nowMs, "检测到本局结算，地图已关闭并转入待机（下局免重复授权）");
            }
            return;
        }
        matchEndStreak = 0;

        // Step A0b: GrabEgg loading screen signals outer<->dungeon scene transition.
        if (matcher.detectGrabEggLoadingScreen(argb, w, h)) {
            if (!sawTransition) {
                transitionFromPhase = phase;
            }
            sawTransition = true;
            transitionWindowUntilMs = nowMs + TRANSITION_WINDOW_MS;
            resetTransitionStreaks();
            prevMiniPatch = null;
            noMinimapSinceMs = nowMs;
            lastDiagStage = "loading_grabegg";
            maybeLogDiag(nowMs);
            publishCurrent(false, "切换场景读条中…");
            return;
        }

        // Branch 1: OUTER_ISLAND — show real outer-island map (3005) + live position tracking.
        if (phase == Phase.OUTER_ISLAND) {
            processOuterIslandFrame(argb, w, h, nowMs);
            return;
        }

        // Branch 2: IN_DUNGEON — require real RGB outer-island big-map match to exit on big-map view.
        // Never triggers on bag/loot/purple UI backgrounds!
        boolean inTransitionFromDungeon = sawTransition
                && transitionFromPhase == Phase.IN_DUNGEON
                && nowMs <= transitionWindowUntilMs;
        VisionMatcher.OuterMatchResult outerBig = matcher.matchOuterIslandBigMap(argb, w, h);
        if (outerBig != null) {
            outerBigMapStreak++;
            if (inTransitionFromDungeon || outerBigMapStreak >= 2) {
                sessionOuterAreaId = outerBig.areaId;
                enterOuterIsland(nowMs, outerBig, false, true);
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
            if (nowMs - noMinimapSinceMs >= 550L
                    && VisionMatcher.frameRgbStd(argb, w, h, Math.max(2, h / 120)) < 24f) {
                if (!sawTransition) transitionFromPhase = phase;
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

        // Read HUD timer / tide / shell coins (fallback smoothly to monotonic countdown).
        readHudClocks(argb, w, h, anchor.cx, anchor.cy, nowMs);

        // Immediately after a loading transition from IN_DUNGEON, prioritize fine door-spawn matching
        // against all 5 outer islands (or the already-locked match island).
        if (inTransitionFromDungeon) {
            VisionMatcher.OuterMatchResult outer = matcher.matchOuterIslandAtDoors(
                    argb, w, h, anchor.cx, anchor.cy, true);
            if (outer == null && sessionOuterAreaId > 0) {
                outer = matcher.matchOuterIslandMinimap(
                        argb, w, h, anchor.cx, anchor.cy, -1f, -1f, false, true, sessionOuterAreaId);
            }
            if (outer != null) {
                boolean instant = (sessionOuterAreaId > 0 && outer.areaId == sessionOuterAreaId)
                        || (outer.rgbNcc >= 0.66f && outer.mad <= 22.0f && outer.margin >= 0.03f);
                if (instant) {
                    sessionOuterAreaId = outer.areaId;
                    enterOuterIsland(nowMs, outer, false, true);
                    return;
                }
                if (outer.areaId == candidateOuterAreaId) {
                    candidateOuterStreak++;
                } else {
                    candidateOuterAreaId = outer.areaId;
                    candidateOuterStreak = 1;
                }
                if (candidateOuterStreak >= 2) {
                    sessionOuterAreaId = outer.areaId;
                    enterOuterIsland(nowMs, outer, false, true);
                    return;
                }
                lastDiagStage = "dg_to_outer:" + outer.areaId + ":" + candidateOuterStreak;
                maybeLogDiag(nowMs);
                return;
            }
            outerConfirmStreak = 0;
            candidateOuterAreaId = -1;
            candidateOuterStreak = 0;
        }

        // Open-World / Lobby auto-exit detector (minimap visible + zero Egg Heist HUD cues).
        if (checkOpenWorldExit(argb, w, h, nowMs)) {
            return;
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
        weakTrackStreak = (tr == null || tr.ncc < 0.52f) ? Math.min(weakTrackStreak + 1, 10) : 0;

        // Long featureless corridor recovery (e.g. 20073 straight corridor -> boss room beyond 184px):
        // Expand strictly floor-connected BFS horizon progressively when tight match weakens.
        if (weakTrackStreak >= 2) {
            float wideMaxWalk = Math.min(760f, 260f + 160f * (weakTrackStreak - 2));
            VisionMatcher.TrackResult wtr = matcher.trackMinimapConnected(
                    matchedMapId, argb, w, h, anchor.cx, anchor.cy,
                    playerX, playerY, playerX, playerY, false, wideMaxWalk);
            if (wtr != null && wtr.ncc >= 0.62f
                    && (tr == null || wtr.ncc >= tr.ncc + 0.14f)
                    && (wtr.margin >= 0.04f || wtr.ncc >= 0.72f)) {
                playerX = wtr.mapX;
                playerY = wtr.mapY;
                lastGoodTrackMs = nowMs;
                lastNcc = wtr.ncc;
                lastTrackGlobal = false;
                lowNccStreak = 0;
                weakTrackStreak = 0;
                outerRescueStreak = 0;
                if (inTransitionFromDungeon && wtr.ncc >= 0.74f) {
                    dungeonStableFrames++;
                    if (dungeonStableFrames >= 4) {
                        sawTransition = false;
                        transitionWindowUntilMs = 0L;
                    }
                }
                recordTrailPoint(playerX, playerY);
                lastDiagStage = "corridor_snap:" + matchedMapId;
                maybeLogDiag(nowMs);
                checkVisitedRooms();
                replanAndPublish();
                return;
            }
        }

        if (tr != null && tr.ncc >= 0.40f) {
            float alpha = (hasOdom && Math.hypot(tr.mapX - predX, tr.mapY - predY) <= 28f) ? 0.72f : SMOOTH_ALPHA;
            playerX = playerX * (1f - alpha) + tr.mapX * alpha;
            playerY = playerY * (1f - alpha) + tr.mapY * alpha;
            lastGoodTrackMs = nowMs;
            lastNcc = tr.ncc;
            lastTrackGlobal = false;
            lowNccStreak = 0;
            outerRescueStreak = 0;
            if (inTransitionFromDungeon && tr.ncc >= 0.74f) {
                dungeonStableFrames++;
                if (dungeonStableFrames >= 4) {
                    sawTransition = false;
                    transitionWindowUntilMs = 0L;
                }
            }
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
            outerRescueStreak = 0;
            lowNccStreak = Math.min(lowNccStreak + 1, 10);
            recordTrailPoint(playerX, playerY);
            lastDiagStage = "odom_dr:" + matchedMapId;
            maybeLogDiag(nowMs);
            checkVisitedRooms();
            replanAndPublish();
            return;
        }

        // Strict missed-loading rescue (IN_DUNGEON -> OUTER_ISLAND):
        // ONLY runs when dungeon tracking is clearly broken (tr == null || tr.ncc < 0.45f),
        // strictly matches outer door spawns, and requires 4 consecutive strong frames on the same areaId.
        if (!inTransitionFromDungeon && (tr == null || tr.ncc < 0.45f)) {
            VisionMatcher.OuterMatchResult outerRescue = matcher.matchOuterIslandAtDoors(
                    argb, w, h, anchor.cx, anchor.cy, false);
            if (outerRescue != null && outerRescue.rgbNcc >= 0.76f && outerRescue.mad <= 17.5f) {
                if (outerRescue.areaId == candidateOuterAreaId) {
                    outerRescueStreak++;
                } else {
                    candidateOuterAreaId = outerRescue.areaId;
                    outerRescueStreak = 1;
                }
                if (outerRescueStreak >= 4) {
                    sessionOuterAreaId = outerRescue.areaId;
                    enterOuterIsland(nowMs, outerRescue, false, true);
                    return;
                }
                lastDiagStage = "outer_rescue:" + outerRescue.areaId + ":" + outerRescueStreak;
                maybeLogDiag(nowMs);
                return;
            }
            outerRescueStreak = 0;
            candidateOuterAreaId = -1;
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

    private void resetTransitionStreaks() {
        outerConfirmStreak = 0;
        outerBigMapStreak = 0;
        outerStayConfirmStreak = 0;
        outerInDgConfirmStreak = 0;
        outerRescueStreak = 0;
        candidateOuterAreaId = -1;
        candidateOuterStreak = 0;
        dungeonConfirmStreak = 0;
        dungeonStableFrames = 0;
    }

    private void readHudClocks(int[] argb, int w, int h, float cx, float cy, long nowMs) {
        HudReader.Reading hud = hudReader.read(argb, w, h, cx, cy);
        lastRawRemainSec = hud.remainSec;
        if (hud.remainSec >= 0) {
            // Fresh-match timer reset guard: if a brand new 15-min match starts while on OUTER_ISLAND,
            // clear stale session dungeon state from the previous match.
            if (phase == Phase.OUTER_ISLAND && sessionDungeonMapId > 0
                    && hud.remainSec >= 840 && lastRemainSec > 0 && hud.remainSec > lastRemainSec + 120) {
                sessionDungeonMapId = -1;
                sessionOuterAreaId = -1;
                lastDungeonX = -1f;
                lastDungeonY = -1f;
                lastDungeonLeftAtMs = 0L;
                visitedRooms.clear();
                lastPlan = null;
                outerTrailPoints.clear();
            }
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
    }

    private boolean checkOpenWorldExit(int[] argb, int w, int h, long nowMs) {
        boolean anyHeistCue = lastRawRemainSec >= 0
                || matcher.detectEggHeistModeHud(argb, w, h)
                || matcher.scoreEggHeistExitDoor(argb, w, h) >= 0.50f;
        if (anyHeistCue) {
            nonHeistMinimapStreak = 0;
            return false;
        }
        nonHeistMinimapStreak++;
        lastDiagStage = "non_heist:" + nonHeistMinimapStreak;
        maybeLogDiag(nowMs);
        if (nonHeistMinimapStreak >= OPEN_WORLD_EXIT_FRAMES) {
            handleMatchEnded(nowMs, "检测到已离开摸蛋玩法，地图已关闭并转入待机");
            return true;
        }
        return false;
    }

    private void processOuterIslandFrame(int[] argb, int w, int h, long nowMs) {
        // 1. Dungeon big map immediately enters IN_DUNGEON and locks that dungeon.
        VisionMatcher.BigMapResult bigMatch = matcher.matchBigMap(argb, w, h);
        if (bigMatch != null) {
            phase = Phase.IN_DUNGEON;
            sawTransition = false;
            transitionWindowUntilMs = 0L;
            resetTransitionStreaks();
            lastDiagStage = "bigmap:" + bigMatch.mapId;
            maybeLogDiag(nowMs);
            applyMatchedMap(bigMatch.mapId, true, false, nowMs);
            return;
        }

        // 2. Real outer-island big map keeps us on outer island and locks the match's outer areaId.
        VisionMatcher.OuterMatchResult outerBig = matcher.matchOuterIslandBigMap(argb, w, h);
        if (outerBig != null) {
            sessionOuterAreaId = outerBig.areaId;
            updateOuterArea(outerBig.areaId);
            outerX = outerBig.mapX;
            outerY = outerBig.mapY;
            hasOuterPosition = true;
            outerMissStreak = 0;
            outerInDgConfirmStreak = 0;
            nonHeistMinimapStreak = 0;
            candidateOuterAreaId = -1;
            candidateOuterStreak = 0;
            lastNcc = outerBig.rgbNcc;
            sawTransition = false;
            transitionWindowUntilMs = 0L;
            recordOuterTrailPoint(outerBig.localX, outerBig.localY);
            lastDiagStage = "outer_big:" + outerBig.areaId;
            maybeLogDiag(nowMs);
            publishOuter(nowMs, outerBig.areaId);
            return;
        }

        // 3. No minimap (bag, loot search, cutscene) -> stay on OUTER_ISLAND unchanged!
        VisionMatcher.MinimapAnchor oa = matcher.locateMinimap(argb, w, h);
        if (oa == null) {
            tickClocks(nowMs);
            if (noMinimapSinceMs == 0L) noMinimapSinceMs = nowMs;
            lastAnchorX = -1f;
            lastAnchorY = -1f;
            lastDiagStage = "outer_no_mini";
            maybeLogDiag(nowMs);
            publishOuter(nowMs, outerAreaId);
            return;
        }
        noMinimapSinceMs = 0L;
        lastAnchorX = oa.cx;
        lastAnchorY = oa.cy;
        headingDeg = oa.headingDeg;
        readHudClocks(argb, w, h, oa.cx, oa.cy, nowMs);

        // Open-World / Lobby auto-exit detector (before outer-island match so Open-World grass/sand can't block exit).
        if (checkOpenWorldExit(argb, w, h, nowMs)) {
            return;
        }

        // 4. Match real outer-island RGB minimap (locked to sessionOuterAreaId once confirmed).
        boolean doGlobal = !hasOuterPosition || outerMissStreak >= 3 || manualRelocateRequested;
        boolean wasManualReloc = manualRelocateRequested;
        if (manualRelocateRequested) manualRelocateRequested = false;

        int lockArea = sessionOuterAreaId > 0 ? sessionOuterAreaId : -1;
        VisionMatcher.OuterMatchResult outer = null;
        if (!doGlobal) {
            outer = matcher.matchOuterIslandMinimap(
                    argb, w, h, oa.cx, oa.cy,
                    hasOuterPosition ? outerX : -1f,
                    hasOuterPosition ? outerY : -1f,
                    true, false, lockArea);
        }
        if (outer == null) {
            if (!doGlobal) outerMissStreak++;
            if (lockArea > 0) {
                outer = matcher.matchOuterIslandMinimap(
                        argb, w, h, oa.cx, oa.cy,
                        hasOuterPosition ? outerX : -1f,
                        hasOuterPosition ? outerY : -1f,
                        false, false, lockArea);
            } else {
                outer = matcher.matchOuterIslandAtDoors(argb, w, h, oa.cx, oa.cy, false);
                if (outer == null) {
                    outer = matcher.matchOuterIslandMinimap(
                            argb, w, h, oa.cx, oa.cy,
                            hasOuterPosition ? outerX : -1f,
                            hasOuterPosition ? outerY : -1f,
                            false, false, -1);
                }
            }
        }

        boolean inTransFromOuter = sawTransition
                && transitionFromPhase == Phase.OUTER_ISLAND
                && nowMs <= transitionWindowUntilMs;

        if (outer != null) {
            int resolvedArea = lockArea > 0 ? lockArea : outer.areaId;
            if (lockArea <= 0) {
                boolean strongLock = outer.rgbNcc >= 0.74f && outer.mad <= 17.5f;
                if (!strongLock) {
                    if (outer.areaId == candidateOuterAreaId) {
                        candidateOuterStreak++;
                    } else {
                        candidateOuterAreaId = outer.areaId;
                        candidateOuterStreak = 1;
                    }
                    if (candidateOuterStreak < 2) {
                        lastDiagStage = "outer_cand:" + outer.areaId + ":" + candidateOuterStreak;
                        maybeLogDiag(nowMs);
                        publishOuter(nowMs, outerAreaId);
                        return;
                    }
                }
                sessionOuterAreaId = outer.areaId;
                candidateOuterAreaId = -1;
                candidateOuterStreak = 0;
                resolvedArea = outer.areaId;
            }
            boolean areaChanged = resolvedArea > 0 && resolvedArea != outerAreaId;
            updateOuterArea(resolvedArea);
            float alpha = (!outer.global && hasOuterPosition && !areaChanged) ? 0.65f : 1.0f;
            outerX = (hasOuterPosition && !areaChanged) ? (outerX * (1f - alpha) + outer.mapX * alpha) : outer.mapX;
            outerY = (hasOuterPosition && !areaChanged) ? (outerY * (1f - alpha) + outer.mapY * alpha) : outer.mapY;
            hasOuterPosition = true;
            outerMissStreak = 0;
            outerInDgConfirmStreak = 0;
            lastNcc = outer.rgbNcc;
            if (inTransFromOuter) {
                outerStayConfirmStreak++;
                if (outerStayConfirmStreak >= 2) {
                    sawTransition = false;
                    transitionWindowUntilMs = 0L;
                }
            }
            if (wasManualReloc) {
                outerTrailPoints.clear();
                mainHandler.post(() -> Toast.makeText(
                        CaptureService.this, "已重定位到外岛当前位置", Toast.LENGTH_SHORT).show());
            }
            float[] local = toOuterLocal(outerX, outerY);
            recordOuterTrailPoint(local[0], local[1]);
            lastDiagStage = (outer.global ? "outer_g:" : "outer_t:") + resolvedArea;
            maybeLogDiag(nowMs);
            publishOuter(nowMs, outerAreaId);
            return;
        }

        // 5. Strict Outer -> Dungeon transition:
        // First confirm relaxed outer island does NOT match (prevents outer terrain bouncing back to dungeon!).
        // Never use global dungeon trackMinimap here (outer minimaps score 0.65-0.78 on dungeon grayscale!).
        outerMissStreak++;
        outerStayConfirmStreak = 0;
        VisionMatcher.OuterMatchResult outerRelaxed = matcher.matchOuterIslandMinimap(
                argb, w, h, oa.cx, oa.cy,
                hasOuterPosition ? outerX : -1f,
                hasOuterPosition ? outerY : -1f,
                false, true, lockArea);
        if (outerRelaxed != null) {
            outerInDgConfirmStreak = 0;
            lastDiagStage = "outer_relaxed_hold";
            maybeLogDiag(nowMs);
            publishOuter(nowMs, outerAreaId);
            return;
        }

        boolean dungeonMatched = false;
        int dgCandidateId = -1;
        if (sessionDungeonMapId > 0 && matcher.hasMap(sessionDungeonMapId)) {
            VisionMatcher.MapGrid mg = matcher.grid(sessionDungeonMapId);
            if (mg != null) {
                VisionMatcher.TrackResult trEnt = matcher.trackMinimap(
                        sessionDungeonMapId, argb, w, h, oa.cx, oa.cy, mg.entranceX, mg.entranceY, 56f, false);
                VisionMatcher.TrackResult trExt = matcher.trackMinimap(
                        sessionDungeonMapId, argb, w, h, oa.cx, oa.cy, mg.exitX, mg.exitY, 56f, false);
                float bestPortal = Math.max(trEnt != null ? trEnt.ncc : -1f, trExt != null ? trExt.ncc : -1f);
                if (bestPortal >= (inTransFromOuter ? 0.70f : 0.74f)) {
                    dungeonMatched = true;
                    dgCandidateId = sessionDungeonMapId;
                }
            }
        }
        if (!dungeonMatched) {
            VisionMatcher.MinimapMatchResult ent = matcher.matchMinimapEntrance(argb, w, h, oa.cx, oa.cy);
            if (ent != null && ((inTransFromOuter && ent.ncc >= 0.68f && ent.margin >= 0.06f)
                    || (!inTransFromOuter && ent.ncc >= 0.74f && ent.margin >= 0.08f))) {
                dungeonMatched = true;
                dgCandidateId = ent.mapId;
            }
        }
        boolean allowDgSwitch = inTransFromOuter || (nowMs - outerEnteredAtMs >= OUTER_SETTLE_GRACE_MS);
        int needConfirm = inTransFromOuter ? 2 : 3;
        if (dungeonMatched && allowDgSwitch) {
            outerInDgConfirmStreak++;
            if (outerInDgConfirmStreak >= needConfirm) {
                if (sessionDungeonMapId > 0 && dgCandidateId == sessionDungeonMapId) {
                    enterDungeonFromOuter(nowMs);
                } else {
                    phase = Phase.IN_DUNGEON;
                    sawTransition = false;
                    transitionWindowUntilMs = 0L;
                    resetTransitionStreaks();
                    applyMatchedMap(dgCandidateId, false, false, nowMs);
                }
                return;
            }
            lastDiagStage = "outer_to_dg:" + outerInDgConfirmStreak;
            maybeLogDiag(nowMs);
            publishOuter(nowMs, outerAreaId);
            return;
        }
        outerInDgConfirmStreak = 0;
        lastDiagStage = "outer_hold";
        maybeLogDiag(nowMs);
        publishOuter(nowMs, outerAreaId);
    }

    private void updateOuterArea(int nextAreaId) {
        int id = nextAreaId > 0 ? nextAreaId : (outerAreaId > 0 ? outerAreaId : 41011);
        if (id != outerAreaId) {
            outerAreaId = id;
            outerTrailPoints.clear();
        }
        if (matchedMapId != outerAreaId) {
            matchedMapId = outerAreaId;
            prefs.edit().putInt("map", outerAreaId).apply();
        }
    }

    private float[] toOuterLocal(float globalX, float globalY) {
        if (matcher != null && matcher.outerGrid() != null) {
            VisionMatcher.OuterArea a = matcher.outerGrid().findAreaById(outerAreaId);
            if (a != null) {
                return new float[]{globalX - a.cropX0, globalY - a.cropY0};
            }
        }
        return new float[]{globalX, globalY};
    }

    private void recordOuterTrailPoint(float lx, float ly) {
        int n = outerTrailPoints.size();
        if (n >= 2) {
            float px = outerTrailPoints.get(n - 2);
            float py = outerTrailPoints.get(n - 1);
            if (Math.hypot(lx - px, ly - py) < 28.0) return;
        }
        outerTrailPoints.add(lx);
        outerTrailPoints.add(ly);
        while (outerTrailPoints.size() > 120) {
            outerTrailPoints.remove(0);
            outerTrailPoints.remove(0);
        }
    }

    private float[] outerTrailArray() {
        int n = outerTrailPoints.size();
        if (n < 4) return null;
        float[] out = new float[n];
        for (int i = 0; i < n; i++) out[i] = outerTrailPoints.get(i);
        return out;
    }

    private void publishOuter(long nowMs, int areaId) {
        int pubId = areaId > 0 ? areaId : (outerAreaId > 0 ? outerAreaId : 41011);
        float[] local = toOuterLocal(outerX, outerY);
        String hint;
        if (hasOuterPosition) {
            hint = sessionDungeonMapId > 0
                    ? ("外岛定位中 · 回地宫恢复 " + sessionDungeonMapId)
                    : "外岛定位中 · 进地宫自动切换";
        } else {
            hint = sessionDungeonMapId > 0
                    ? ("外岛中 · 回地宫恢复 " + sessionDungeonMapId)
                    : "外岛中 · 识别位置中…";
        }
        LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                true, pubId, hasOuterPosition, local[0], local[1], headingDeg, lastNcc,
                lastRemainSec, lastTideSec, lastCoins, lastCoinGoal,
                false, false, null, visitedRooms, hint,
                false, false, outerTrailArray()
        ));
    }

    private void enterDungeonFromOuter(long nowMs) {
        boolean restoreQuick = !sawTransition && lastDungeonX >= 0f && lastDungeonY >= 0f
                && lastDungeonLeftAtMs > 0L && (nowMs - lastDungeonLeftAtMs) <= 8000L;
        phase = Phase.IN_DUNGEON;
        sawTransition = false;
        transitionWindowUntilMs = 0L;
        resetTransitionStreaks();
        noMinimapSinceMs = 0L;
        if (sessionDungeonMapId > 0 && matcher != null && matcher.hasMap(sessionDungeonMapId)) {
            matchedMapId = sessionDungeonMapId;
            mapLockedByVision = true;
            if (restoreQuick) {
                playerX = lastDungeonX;
                playerY = lastDungeonY;
                hasPosition = true;
            } else {
                hasPosition = false;
            }
            lowNccStreak = 0;
            weakTrackStreak = 0;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            if (!restoreQuick) trailPoints.clear();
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
            weakTrackStreak = 0;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            trailPoints.clear();
            manualRelocateRequested = false;
        }
    }

    private void enterOuterIsland(long nowMs, VisionMatcher.OuterMatchResult outer,
                                  boolean clearSession, boolean expandOverlay) {
        if (phase == Phase.IN_DUNGEON && hasPosition) {
            lastDungeonX = playerX;
            lastDungeonY = playerY;
            lastDungeonLeftAtMs = nowMs;
        }
        phase = Phase.OUTER_ISLAND;
        standbyMode = false;
        mapLockedByVision = false;
        outerEnteredAtMs = nowMs;
        hasPosition = false;
        prevMiniPatch = null;
        prevMiniPatchMs = 0L;
        trailPoints.clear();
        lowNccStreak = 0;
        weakTrackStreak = 0;
        nonHeistMinimapStreak = 0;
        sawTransition = false;
        transitionWindowUntilMs = 0L;
        resetTransitionStreaks();
        noMinimapSinceMs = 0L;
        manualRelocateRequested = false;
        if (clearSession) {
            sessionDungeonMapId = -1;
            lastDungeonX = -1f;
            lastDungeonY = -1f;
            lastDungeonLeftAtMs = 0L;
            visitedRooms.clear();
            lastPlan = null;
        }
        int nextArea = (outer != null && outer.areaId > 0)
                ? outer.areaId
                : (sessionOuterAreaId > 0 ? sessionOuterAreaId : (outerAreaId > 0 ? outerAreaId : 41011));
        outerAreaId = nextArea;
        matchedMapId = outerAreaId;
        prefs.edit().putInt("map", outerAreaId).apply();
        if (outer != null && outer.mapX >= 0f && outer.mapY >= 0f) {
            outerX = outer.mapX;
            outerY = outer.mapY;
            hasOuterPosition = true;
            outerMissStreak = 0;
            outerTrailPoints.clear();
            recordOuterTrailPoint(outer.localX, outer.localY);
        } else {
            hasOuterPosition = false;
            outerTrailPoints.clear();
        }
        lastDiagStage = "to_outer:" + outerAreaId;
        maybeLogDiag(nowMs);
        publishOuter(nowMs, outerAreaId);
        mainHandler.post(() -> {
            if (expandOverlay && OverlayService.isRunning()) {
                try {
                    startService(new Intent(CaptureService.this, OverlayService.class)
                            .setAction(OverlayService.EXPAND_MAP));
                } catch (RuntimeException ignored) {
                }
            }
            Toast.makeText(CaptureService.this,
                    clearSession ? "已进入外岛地图" : "已回到外岛，已切换外岛地图", Toast.LENGTH_SHORT).show();
        });
    }

    private void handleMatchEnded(long nowMs, String toastMsg) {
        boolean keepStandby = prefs.getBoolean("tracking.standby_on_exit", true);
        if (keepStandby) {
            phase = Phase.STANDBY_WORLD;
            transitionFromPhase = Phase.STANDBY_WORLD;
            standbyMode = true;
            standbyEnteredAtMs = nowMs;
            sessionDungeonMapId = -1;
            sawTransition = false;
            transitionWindowUntilMs = 0L;
            resetTransitionStreaks();
            weakTrackStreak = 0;
            nonHeistMinimapStreak = 0;
            lastRawRemainSec = -1;
            lastRemainSec = -1;
            lastTideSec = -1;
            noMinimapSinceMs = 0L;
            matchEndStreak = 0;
            mapLockedByVision = false;
            hasPosition = false;
            hasOuterPosition = false;
            outerAreaId = -1;
            sessionOuterAreaId = -1;
            candidateOuterAreaId = -1;
            candidateOuterStreak = 0;
            lastDungeonX = -1f;
            lastDungeonY = -1f;
            lastDungeonLeftAtMs = 0L;
            outerEnteredAtMs = 0L;
            outerMissStreak = 0;
            outerTrailPoints.clear();
            matchedMapId = -1;
            lastPlan = null;
            visitedRooms.clear();
            keyUsed = false;
            lowNccStreak = 0;
            prevMiniPatch = null;
            prevMiniPatchMs = 0L;
            trailPoints.clear();
            manualRelocateRequested = false;
            android.util.Log.i("AniimoCapture", "Match ended — collapsing map and entering standby: " + toastMsg);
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
                Toast.makeText(CaptureService.this, toastMsg, Toast.LENGTH_SHORT).show();
            });
            return;
        }
        if (stopping) return;
        stopping = true;
        android.util.Log.i("AniimoCapture", "Match ended — auto-stopping tracking and collapsing map");
        mainHandler.post(() -> {
            if (OverlayService.isRunning()) {
                try {
                    startService(new Intent(CaptureService.this, OverlayService.class)
                            .setAction(OverlayService.COLLAPSE));
                } catch (RuntimeException ignored) {
                }
            }
            Toast.makeText(CaptureService.this, "检测到本局结束，已停止追踪并关闭地图", Toast.LENGTH_SHORT).show();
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
        if (MapRepository.isOuterIslandId(mapId)) {
            if (mapId >= 41011 && mapId <= 41015) {
                outerAreaId = mapId;
                if (fromManual) sessionOuterAreaId = mapId;
            }
            enterOuterIsland(nowMs, null, false, false);
            return;
        }
        if (!fromManual && mapLockedByVision && matcher != null && matcher.hasMap(matchedMapId)) {
            return;
        }
        boolean newlyLocked = !mapLockedByVision;
        boolean changed = (mapId != matchedMapId);
        phase = Phase.IN_DUNGEON;
        standbyMode = false;
        sawTransition = false;
        transitionWindowUntilMs = 0L;
        resetTransitionStreaks();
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
