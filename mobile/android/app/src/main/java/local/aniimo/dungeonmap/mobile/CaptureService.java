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
    private static final long MOTION_INTERVAL_MS = 120L;
    private static final long STILL_DELAY_MS = 1000L;
    private static final long STANDBY_INTERVAL_MS = 2500L;
    private static final float ROOM_VISIT_RADIUS_PX = 85f;
    private static final float SMOOTH_ALPHA = 0.55f;
    private static final int EGG_HEIST_EXIT_FRAMES = 18;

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

    private int capW, capH, realW, realH;
    private int[] pixelBuf;
    private volatile boolean stopping = false;
    private volatile long lastProcessedMs = 0L;
    private volatile long lastMotionCheckMs = 0L;
    private long lastMotionDetectedMs = 0L;
    private boolean gameActive = false;
    private boolean standbyMode = false;
    private byte[] prevMotionGrid = null;
    private final byte[] currMotionGrid = new byte[VisionMatcher.MOTION_LEN];
    private final Runnable stillnessRunnable = () -> {
        if (!stopping && gameActive && SystemClock.elapsedRealtime() - lastMotionDetectedMs >= STILL_DELAY_MS - 30L) {
            gameActive = false;
            LiveTrackingState.publishGameActive(false);
        }
    };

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
    private boolean eggHeistHudSeen = false;
    private int eggHeistMissingStreak = 0;
    private long lastGoodTrackMs = 0L;
    private float pendingGlobalX = -1f, pendingGlobalY = -1f;
    private int pendingGlobalStreak = 0;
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

            matchedMapId = prefs.getInt("map", -1);
            mapLockedByVision = false;
            framesReceived = 0L;
            lastDiagLogMs = 0L;
            lastDiagStage = "waiting";
            lastLoggedStage = "";
            eggHeistHudSeen = false;
            eggHeistMissingStreak = 0;
            lastGoodTrackMs = 0L;
            pendingGlobalX = -1f;
            pendingGlobalY = -1f;
            pendingGlobalStreak = 0;
            lastMotionCheckMs = 0L;
            lastMotionDetectedMs = 0L;
            gameActive = false;
            standbyMode = false;
            prevMotionGrid = null;
            LiveTrackingState.setForceReplanCallback(() -> {
                Handler h = visionHandler;
                if (h != null && !stopping) {
                    h.post(this::replanAndPublish);
                }
            });
            LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                    true, matchedMapId, false, 0f, 0f, 0f, 0f,
                    -1, -1, 0, 300000, false, false, null, null,
                    "等待录屏画面（请选整个屏幕）"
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

            boolean runMotion;
            boolean runVision;
            if (standbyMode) {
                if (now - lastProcessedMs < STANDBY_INTERVAL_MS) return;
                lastProcessedMs = now;
                runMotion = false;
                runVision = true;
            } else {
                runMotion = (now - lastMotionCheckMs >= MOTION_INTERVAL_MS);
                runVision = (now - lastProcessedMs >= MIN_INTERVAL_MS);
                if (!runMotion && !runVision) return;
            }

            int w = image.getWidth();
            int h = image.getHeight();
            if (runVision) framesReceived++;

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
                if (standbyMode) return;
                if (runVision && eggHeistHudSeen) {
                    eggHeistMissingStreak += 2;
                    if (eggHeistMissingStreak >= EGG_HEIST_EXIT_FRAMES) {
                        handleLeftEggHeist();
                        return;
                    }
                }
                if (runVision) {
                    lastProcessedMs = now;
                    lastDiagStage = "portrait(" + activeW + "x" + activeH + ")";
                    maybeLogDiag(now);
                    publishCurrent(false, "请横屏进入游戏");
                }
                return;
            }
            int[] useBuf = pixelBuf;
            if (x0 > 2 || y0 > 2 || x1 < w - 3 || y1 < h - 3) {
                useBuf = new int[activeW * activeH];
                for (int y = 0; y < activeH; y++) {
                    System.arraycopy(pixelBuf, (y0 + y) * w + x0, useBuf, y * activeW, activeW);
                }
            }
            if (standbyMode) {
                ensureEnginesLoaded();
                if (matcher != null && (matcher.detectEggHeistHud(useBuf, activeW, activeH)
                        || matcher.matchBigMap(useBuf, activeW, activeH) != null)) {
                    standbyMode = false;
                    eggHeistHudSeen = true;
                    eggHeistMissingStreak = 0;
                    mapLockedByVision = false;
                    hasPosition = false;
                    gameActive = false;
                    prevMotionGrid = null;
                    lastMotionCheckMs = 0L;
                    android.util.Log.i("AniimoCapture", "Detected Egg Heist HUD — waking up from standby");
                    mainHandler.post(() -> Toast.makeText(
                            CaptureService.this, "已进入摸蛋玩法，自动恢复识图追踪", Toast.LENGTH_SHORT).show());
                    processFrame(useBuf, activeW, activeH, now);
                }
                return;
            }
            if (runMotion) {
                lastMotionCheckMs = now;
                updateMotionState(useBuf, activeW, activeH, now);
            }
            if (runVision) {
                lastProcessedMs = now;
                processFrame(useBuf, activeW, activeH, now);
            }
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

    private void updateMotionState(int[] argb, int w, int h, long nowMs) {
        boolean resetRef = LiveTrackingState.consumeMotionRefReset();
        if (LiveTrackingState.isMotionSuppressed(nowMs) || resetRef) {
            if (prevMotionGrid == null) prevMotionGrid = new byte[VisionMatcher.MOTION_LEN];
            VisionMatcher.sampleMotionGrid(argb, w, h, prevMotionGrid);
            return;
        }
        VisionMatcher.sampleMotionGrid(argb, w, h, currMotionGrid);
        if (prevMotionGrid == null) {
            prevMotionGrid = new byte[VisionMatcher.MOTION_LEN];
            System.arraycopy(currMotionGrid, 0, prevMotionGrid, 0, VisionMatcher.MOTION_LEN);
            return;
        }
        if (VisionMatcher.detectFrameMotion(prevMotionGrid, currMotionGrid)) {
            lastMotionDetectedMs = nowMs;
            Handler hdl = visionHandler;
            if (hdl != null) {
                hdl.removeCallbacks(stillnessRunnable);
                hdl.postDelayed(stillnessRunnable, STILL_DELAY_MS + 40L);
            }
            if (!gameActive) {
                gameActive = true;
                LiveTrackingState.publishGameActive(true);
            }
        }
        System.arraycopy(currMotionGrid, 0, prevMotionGrid, 0, VisionMatcher.MOTION_LEN);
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
                    + " stage=" + lastDiagStage
                    + " locked=" + mapLockedByVision
                    + " map=" + matchedMapId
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
        // Wide transparent overlays cover >50% of screen area; excluding them starves matchBigMap.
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
            eggHeistHudSeen = true;
            eggHeistMissingStreak = 0;
            if (gameActive) {
                gameActive = false;
                if (visionHandler != null) visionHandler.removeCallbacks(stillnessRunnable);
                LiveTrackingState.publishGameActive(false);
            }
            lastDiagStage = "bigmap:" + bigMatch.mapId;
            lastTrackGlobal = false;
            maybeLogDiag(nowMs);
            applyMatchedMap(bigMatch.mapId, true, nowMs);
            return;
        }

        // Step A2: Detect the 3 fixed top-right Egg Heist HUD icons (!, bag, compass).
        // Auto-stop tracking and collapse the map after ~12s away from Egg Heist gameplay.
        boolean inEggHeist = matcher.detectEggHeistHud(argb, w, h);
        if (inEggHeist) {
            eggHeistHudSeen = true;
            eggHeistMissingStreak = 0;
        } else if (eggHeistHudSeen || mapLockedByVision) {
            eggHeistMissingStreak++;
            if (eggHeistMissingStreak >= EGG_HEIST_EXIT_FRAMES) {
                handleLeftEggHeist();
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
        lastAnchorX = anchor.cx;
        lastAnchorY = anchor.cy;
        headingDeg = anchor.headingDeg;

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
                    applyMatchedMap(miniMatch.mapId, false, nowMs);
                    playerX = miniMatch.mapX;
                    playerY = miniMatch.mapY;
                    hasPosition = true;
                    lastNcc = miniMatch.ncc;
                    lastTrackGlobal = false;
                    lowNccStreak = 0;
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

        // After prolonged tracking loss (>= 12 frames), allow switching to a different dungeon
        // ONLY on very strong minimap entrance consensus for 2 consecutive frames.
        if (lowNccStreak >= 12) {
            VisionMatcher.MinimapMatchResult miniMatch = matcher.matchMinimapEntrance(argb, w, h, anchor.cx, anchor.cy);
            if (miniMatch != null && miniMatch.mapId != matchedMapId
                    && miniMatch.ncc >= 0.78f && miniMatch.margin >= 0.12f) {
                if (miniMatch.mapId == candidateMiniMapId) {
                    candidateMiniStreak++;
                } else {
                    candidateMiniMapId = miniMatch.mapId;
                    candidateMiniStreak = 1;
                }
                if (candidateMiniStreak >= 2) {
                    applyMatchedMap(miniMatch.mapId, false, nowMs);
                    playerX = miniMatch.mapX;
                    playerY = miniMatch.mapY;
                    hasPosition = true;
                    lastNcc = miniMatch.ncc;
                    lastTrackGlobal = false;
                    lowNccStreak = 0;
                    lastDiagStage = "mini_relock:" + miniMatch.mapId;
                    maybeLogDiag(nowMs);
                    checkVisitedRooms();
                    replanAndPublish();
                    return;
                }
            } else {
                candidateMiniMapId = -1;
                candidateMiniStreak = 0;
            }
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
            // Try entrance-local first; if weak (< 0.65), immediately run unbiased global search
            // so opening the big map mid-dungeon locates the player on the very first frame.
            tr = matcher.trackMinimap(matchedMapId, argb, w, h, anchor.cx, anchor.cy, playerX, playerY, 96f, false);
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
                pendingGlobalStreak = 0;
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

        float dtSec = lastGoodTrackMs > 0L
                ? Math.max(0.5f, Math.min(4.0f, (nowMs - lastGoodTrackMs) / 1000f))
                : 1.0f;
        float maxMovePx = 42f + 52f * dtSec;

        if (lowNccStreak < 5) {
            // Stay strictly local with quadratic motion prior; hold last position on brief glitches.
            tr = matcher.trackMinimap(matchedMapId, argb, w, h, anchor.cx, anchor.cy, playerX, playerY, maxMovePx, false);
            boolean wallHop = false;
            if (tr != null) {
                float stepDist = (float) Math.hypot(tr.mapX - playerX, tr.mapY - playerY);
                if (stepDist > 68f && dtSec < 1.8f && tr.ncc < 0.62f) {
                    wallHop = true;
                }
            }
            if (tr != null && tr.ncc >= 0.42f && !wallHop) {
                playerX = playerX * (1f - SMOOTH_ALPHA) + tr.mapX * SMOOTH_ALPHA;
                playerY = playerY * (1f - SMOOTH_ALPHA) + tr.mapY * SMOOTH_ALPHA;
                lastGoodTrackMs = nowMs;
                lastNcc = tr.ncc;
                lastTrackGlobal = false;
                lowNccStreak = 0;
                pendingGlobalStreak = 0;
                lastDiagStage = "tracking:" + matchedMapId;
                maybeLogDiag(nowMs);
                checkVisitedRooms();
                replanAndPublish();
            } else {
                lowNccStreak++;
                float bestWeak = tr != null ? tr.ncc : 0f;
                lastNcc = bestWeak;
                lastTrackGlobal = false;
                lastDiagStage = wallHop ? "hold_hop" : "weak_ncc";
                maybeLogDiag(nowMs);
                if (overlayOverMini && lowNccStreak >= 3) {
                    publishCurrent(true, "小地图可能被遮挡，请微调浮窗");
                } else {
                    publishCurrent(false, "定位信号弱(匹配度" + Math.round(bestWeak * 100f) + "%)，保持当前位置");
                }
            }
            return;
        }

        // Prolonged tracking loss (>= 5 frames): run global search with nearest-peak tie-breaking.
        tr = matcher.trackMinimap(matchedMapId, argb, w, h, anchor.cx, anchor.cy, playerX, playerY, maxMovePx, true);
        if (tr != null) {
            float jumpDist = (float) Math.hypot(tr.mapX - playerX, tr.mapY - playerY);
            boolean accept = false;
            if (jumpDist <= 140f) {
                accept = true;
            } else if (tr.ncc >= 0.60f) {
                if (pendingGlobalStreak > 0
                        && Math.hypot(tr.mapX - pendingGlobalX, tr.mapY - pendingGlobalY) <= 64f) {
                    pendingGlobalStreak++;
                } else {
                    pendingGlobalX = tr.mapX;
                    pendingGlobalY = tr.mapY;
                    pendingGlobalStreak = 1;
                }
                if ((pendingGlobalStreak >= 2 && tr.margin >= 0.05f)
                        || (pendingGlobalStreak >= 3 && tr.ncc >= 0.68f)) {
                    accept = true;
                }
            }
            if (accept) {
                playerX = tr.mapX;
                playerY = tr.mapY;
                lastGoodTrackMs = nowMs;
                lastNcc = tr.ncc;
                lastTrackGlobal = true;
                lowNccStreak = 0;
                pendingGlobalStreak = 0;
                lastDiagStage = "tracking_g:" + matchedMapId;
                maybeLogDiag(nowMs);
                checkVisitedRooms();
                replanAndPublish();
                return;
            }
        }
        lowNccStreak++;
        float bestWeak = tr != null ? tr.ncc : 0f;
        lastNcc = bestWeak;
        lastTrackGlobal = tr != null;
        lastDiagStage = "hold_global";
        maybeLogDiag(nowMs);
        if (overlayOverMini) {
            publishCurrent(true, "小地图可能被遮挡，请微调浮窗");
        } else {
            publishCurrent(false, "防漂移保护中，确认新位置…");
        }
    }

    private void handleLeftEggHeist() {
        boolean keepStandby = prefs.getBoolean("tracking.standby_on_exit", true);
        if (keepStandby) {
            standbyMode = true;
            mapLockedByVision = false;
            hasPosition = false;
            matchedMapId = -1;
            lastPlan = null;
            visitedRooms.clear();
            keyUsed = false;
            eggHeistHudSeen = false;
            eggHeistMissingStreak = 0;
            gameActive = false;
            prevMotionGrid = null;
            lowNccStreak = 0;
            pendingGlobalStreak = 0;
            if (visionHandler != null) visionHandler.removeCallbacks(stillnessRunnable);
            android.util.Log.i("AniimoCapture", "Left Egg Heist HUD — collapsing map and entering standby");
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
                        "已离开摸蛋玩法，地图已关闭并转入待机（下局免重复授权）", Toast.LENGTH_SHORT).show();
            });
            return;
        }
        if (stopping) return;
        stopping = true;
        android.util.Log.i("AniimoCapture", "Left Egg Heist HUD, auto-stopping tracking and collapsing map");
        mainHandler.post(() -> {
            if (OverlayService.isRunning()) {
                try {
                    startService(new Intent(CaptureService.this, OverlayService.class)
                            .setAction(OverlayService.COLLAPSE));
                } catch (RuntimeException ignored) {
                }
            }
            Toast.makeText(CaptureService.this, "已离开摸蛋玩法，自动停止追踪并关闭地图", Toast.LENGTH_SHORT).show();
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

    private void applyMatchedMap(int mapId, boolean fromBigMap, long nowMs) {
        boolean newlyLocked = !mapLockedByVision;
        boolean changed = (mapId != matchedMapId);
        mapLockedByVision = true;
        if (changed || newlyLocked) {
            matchedMapId = mapId;
            prefs.edit().putInt("map", mapId).apply();
            visitedRooms.clear();
            keyUsed = false;
            hasPosition = false;
            lowNccStreak = 0;
            lastGoodTrackMs = 0L;
            pendingGlobalX = -1f;
            pendingGlobalY = -1f;
            pendingGlobalStreak = 0;
            lastMotionCheckMs = 0L;
            lastMotionDetectedMs = 0L;
            gameActive = false;
            standbyMode = false;
            prevMotionGrid = null;
            candidateMiniMapId = -1;
            candidateMiniStreak = 0;
            lastPlan = null;
            lastCoins = 0;
            if (fromBigMap) {
                lastRemainSec = 900;
                lastRemainAtMs = nowMs;
            }
            LiveTrackingState.resetRunForMap(mapId);
            mainHandler.post(() -> Toast.makeText(
                    CaptureService.this, "已自动识别地宫 " + mapId, Toast.LENGTH_SHORT).show());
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

    private void publishCurrent(boolean occluded, String hint) {
        LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                true, matchedMapId, hasPosition, playerX, playerY, headingDeg, lastNcc,
                lastRemainSec, lastTideSec, lastCoins, lastCoinGoal,
                LiveTrackingState.isForceExtract(), occluded, lastPlan, visitedRooms, hint,
                gameActive, standbyMode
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
            if (visionHandler != null) visionHandler.removeCallbacks(stillnessRunnable);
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
