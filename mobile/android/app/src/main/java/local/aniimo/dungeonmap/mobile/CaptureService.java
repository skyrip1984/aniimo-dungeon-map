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
    private static final float ROOM_VISIT_RADIUS_PX = 85f;
    private static final float SMOOTH_ALPHA = 0.55f;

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

    // Tracking session state (vision thread only)
    private int matchedMapId = -1;
    private boolean hasPosition = false;
    private float playerX = 0f, playerY = 0f, headingDeg = 0f, lastNcc = 0f;
    private int lowNccStreak = 0;
    private int candidateMiniMapId = -1;
    private int candidateMiniStreak = 0;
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
    };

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
            LiveTrackingState.setForceReplanCallback(() -> {
                Handler h = visionHandler;
                if (h != null && !stopping) {
                    h.post(this::replanAndPublish);
                }
            });
            LiveTrackingState.publish(new LiveTrackingState.Snapshot(
                    true, matchedMapId, false, 0f, 0f, 0f, 0f,
                    -1, -1, 0, 300000, false, false, null, null,
                    "识图中…打开大地图或进入地宫"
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

    private void ensureEnginesLoaded() {
        if (matcher != null && router != null) return;
        try {
            if (matcher == null) {
                MapRepository repo = MapRepository.get(this);
                try (InputStream in = getAssets().open("generated/match_grids.bin.gz")) {
                    matcher = VisionMatcher.loadFromStream(in, repo.maps);
                }
            }
            if (router == null) {
                try (InputStream in = getAssets().open("generated/nav.json.gz")) {
                    router = DynamicRouter.loadFromStream(in);
                }
            }
        } catch (Exception error) {
            android.util.Log.e("AniimoCapture", "Failed loading vision/nav assets", error);
        }
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || stopping) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastProcessedMs < MIN_INTERVAL_MS) return;
            lastProcessedMs = now;

            int w = image.getWidth();
            int h = image.getHeight();
            if (w <= h) return; // Skip portrait frames (game is landscape)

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
            processFrame(pixelBuf, w, h, now);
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

    private void processFrame(int[] argb, int w, int h, long nowMs) {
        ensureEnginesLoaded();
        if (matcher == null || router == null) return;

        // Step A: Primary — Dungeon big-map auto-matching (near-100% accuracy even under 99% fog).
        VisionMatcher.BigMapResult bigMatch = matcher.matchBigMap(argb, w, h);
        if (bigMatch != null) {
            applyMatchedMap(bigMatch.mapId, true, nowMs);
            return;
        }

        // Step B: Skip minimap tracking if our own expanded overlay sits over the top-left minimap.
        Rect overlayRect = LiveTrackingState.getExpandedOverlayRect();
        if (overlayRect != null) {
            Rect miniZone = new Rect(0, 0, Math.round(realW * 0.24f), Math.round(realH * 0.32f));
            if (Rect.intersects(overlayRect, miniZone)) {
                publishCurrent(true, "请移开左上角小地图");
                return;
            }
        }

        // Step C: Locate top-left North-Up circular minimap & player arrow heading.
        VisionMatcher.MinimapAnchor anchor = matcher.locateMinimap(argb, w, h);
        if (anchor == null) {
            tickClocks(nowMs);
            return;
        }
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

        // If no map matched yet (or very low confidence), try minimap entrance fallback (2 agreeing frames).
        if (!matcher.hasMap(matchedMapId) || (!hasPosition && candidateMiniStreak < 2)) {
            VisionMatcher.MinimapMatchResult miniMatch = matcher.matchMinimapEntrance(argb, w, h, anchor.cx, anchor.cy);
            if (miniMatch != null) {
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
                    lowNccStreak = 0;
                    checkVisitedRooms();
                    replanAndPublish();
                    return;
                }
            }
        }

        if (!matcher.hasMap(matchedMapId)) {
            publishCurrent(false, "识图中…打开大地图即可秒匹配");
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

        boolean doGlobal = lowNccStreak >= 3;
        VisionMatcher.TrackResult tr = matcher.trackMinimap(
                matchedMapId, argb, w, h, anchor.cx, anchor.cy, playerX, playerY, doGlobal);
        if (tr != null && tr.ncc >= 0.42f) {
            if (!hasPosition || tr.global) {
                playerX = tr.mapX;
                playerY = tr.mapY;
            } else {
                playerX = playerX * (1f - SMOOTH_ALPHA) + tr.mapX * SMOOTH_ALPHA;
                playerY = playerY * (1f - SMOOTH_ALPHA) + tr.mapY * SMOOTH_ALPHA;
            }
            hasPosition = true;
            lastNcc = tr.ncc;
            lowNccStreak = 0;
            checkVisitedRooms();
            replanAndPublish();
        } else {
            lowNccStreak++;
            publishCurrent(false, hasPosition ? "定位信号弱，重新搜索中…" : "等待进入地宫小地图…");
        }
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
        boolean changed = (mapId != matchedMapId);
        if (changed) {
            matchedMapId = mapId;
            prefs.edit().putInt("map", mapId).apply();
            visitedRooms.clear();
            keyUsed = false;
            hasPosition = false;
            lowNccStreak = 0;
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
                LiveTrackingState.isForceExtract(), occluded, lastPlan, visitedRooms, hint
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
