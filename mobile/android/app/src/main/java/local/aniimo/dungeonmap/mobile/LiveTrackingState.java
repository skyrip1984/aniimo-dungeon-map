package local.aniimo.dungeonmap.mobile;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe shared state between CaptureService (background vision thread)
 * and OverlayService / SettingsActivity (main thread).
 */
final class LiveTrackingState {
    static final class Snapshot {
        final boolean captureActive;
        final int matchedMapId;
        final boolean hasPosition;
        final float playerX;
        final float playerY;
        final float headingDeg;
        final float confidence;
        final int remainSec;
        final int tideSec;
        final int coins;
        final int coinGoal;
        final boolean forceExtract;
        final boolean minimapOccluded;
        final DynamicRouter.Plan plan;
        final Set<Integer> visitedRooms;
        final String statusHint;
        final boolean gameActive;
        final boolean standby;
        final float[] trailPoints;

        Snapshot(boolean captureActive, int matchedMapId, boolean hasPosition,
                 float playerX, float playerY, float headingDeg, float confidence,
                 int remainSec, int tideSec, int coins, int coinGoal,
                 boolean forceExtract, boolean minimapOccluded,
                 DynamicRouter.Plan plan, Set<Integer> visitedRooms, String statusHint) {
            this(captureActive, matchedMapId, hasPosition, playerX, playerY, headingDeg, confidence,
                    remainSec, tideSec, coins, coinGoal, forceExtract, minimapOccluded,
                    plan, visitedRooms, statusHint, false, false, null);
        }

        Snapshot(boolean captureActive, int matchedMapId, boolean hasPosition,
                 float playerX, float playerY, float headingDeg, float confidence,
                 int remainSec, int tideSec, int coins, int coinGoal,
                 boolean forceExtract, boolean minimapOccluded,
                 DynamicRouter.Plan plan, Set<Integer> visitedRooms, String statusHint,
                 boolean gameActive, boolean standby) {
            this(captureActive, matchedMapId, hasPosition, playerX, playerY, headingDeg, confidence,
                    remainSec, tideSec, coins, coinGoal, forceExtract, minimapOccluded,
                    plan, visitedRooms, statusHint, gameActive, standby, null);
        }

        Snapshot(boolean captureActive, int matchedMapId, boolean hasPosition,
                 float playerX, float playerY, float headingDeg, float confidence,
                 int remainSec, int tideSec, int coins, int coinGoal,
                 boolean forceExtract, boolean minimapOccluded,
                 DynamicRouter.Plan plan, Set<Integer> visitedRooms, String statusHint,
                 boolean gameActive, boolean standby, float[] trailPoints) {
            this.captureActive = captureActive;
            this.matchedMapId = matchedMapId;
            this.hasPosition = hasPosition;
            this.playerX = playerX;
            this.playerY = playerY;
            this.headingDeg = headingDeg;
            this.confidence = confidence;
            this.remainSec = remainSec;
            this.tideSec = tideSec;
            this.coins = coins;
            this.coinGoal = coinGoal;
            this.forceExtract = forceExtract;
            this.minimapOccluded = minimapOccluded;
            this.plan = plan;
            this.visitedRooms = visitedRooms == null
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(new HashSet<>(visitedRooms));
            this.statusHint = statusHint == null ? "" : statusHint;
            this.gameActive = gameActive;
            this.standby = standby;
            this.trailPoints = (trailPoints == null || trailPoints.length == 0)
                    ? new float[0]
                    : trailPoints.clone();
        }

        static Snapshot inactive() {
            return new Snapshot(false, -1, false, 0f, 0f, 0f, 0f,
                    -1, -1, -1, 300000, false, false, null, null, "", false, false, null);
        }
    }

    interface Listener {
        void onSnapshot(Snapshot snapshot);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile Snapshot current = Snapshot.inactive();
    private static volatile Rect expandedOverlayRect = null;
    private static volatile boolean forceExtractFlag = false;
    private static volatile Runnable forceReplanCallback = null;
    private static volatile java.util.function.IntConsumer manualMapCallback = null;
    private static volatile Runnable relocateCallback = null;
    private static volatile long suppressMotionUntilMs = 0L;
    private static volatile boolean resetMotionRef = false;

    private LiveTrackingState() {
    }

    static Snapshot get() {
        return current;
    }

    static boolean isActive() {
        return current.captureActive;
    }

    static void addListener(Listener l) {
        if (l == null) return;
        LISTENERS.addIfAbsent(l);
        final Snapshot snap = current;
        MAIN.post(() -> l.onSnapshot(snap));
    }

    static void removeListener(Listener l) {
        if (l != null) LISTENERS.remove(l);
    }

    static void setExpandedOverlayRect(Rect rect) {
        expandedOverlayRect = rect == null ? null : new Rect(rect);
    }

    static Rect getExpandedOverlayRect() {
        Rect r = expandedOverlayRect;
        return r == null ? null : new Rect(r);
    }

    static void setForceReplanCallback(Runnable cb) {
        forceReplanCallback = cb;
    }

    static void setManualMapCallback(java.util.function.IntConsumer cb) {
        manualMapCallback = cb;
    }

    static void notifyManualMapSelected(int mapId) {
        java.util.function.IntConsumer cb = manualMapCallback;
        if (cb != null && current.captureActive) {
            cb.accept(mapId);
        }
    }

    static void setRelocateCallback(Runnable cb) {
        relocateCallback = cb;
    }

    static void requestGlobalRelocate() {
        Runnable cb = relocateCallback;
        if (cb != null && current.captureActive) {
            cb.run();
        }
    }

    static boolean isForceExtract() {
        return forceExtractFlag;
    }

    static void toggleForceExtract() {
        forceExtractFlag = !forceExtractFlag;
        Snapshot s = current;
        if (s.captureActive) {
            publish(new Snapshot(
                    s.captureActive, s.matchedMapId, s.hasPosition,
                    s.playerX, s.playerY, s.headingDeg, s.confidence,
                    s.remainSec, s.tideSec, s.coins, s.coinGoal,
                    forceExtractFlag, s.minimapOccluded, s.plan, s.visitedRooms, s.statusHint,
                    s.gameActive, s.standby, s.trailPoints
            ));
            Runnable cb = forceReplanCallback;
            if (cb != null) cb.run();
        }
    }

    static void publishGameActive(boolean active) {
        Snapshot s = current;
        if (!s.captureActive || s.gameActive == active) return;
        publish(new Snapshot(
                s.captureActive, s.matchedMapId, s.hasPosition,
                s.playerX, s.playerY, s.headingDeg, s.confidence,
                s.remainSec, s.tideSec, s.coins, s.coinGoal,
                s.forceExtract, s.minimapOccluded, s.plan, s.visitedRooms, s.statusHint,
                active, s.standby, s.trailPoints
        ));
    }

    static void notifyOverlayAlphaTransition(long durationMs) {
        long until = SystemClock.elapsedRealtime() + Math.max(0L, durationMs);
        if (until > suppressMotionUntilMs) suppressMotionUntilMs = until;
        resetMotionRef = true;
    }

    static boolean isMotionSuppressed(long nowMs) {
        return nowMs < suppressMotionUntilMs;
    }

    static boolean consumeMotionRefReset() {
        if (resetMotionRef) {
            resetMotionRef = false;
            return true;
        }
        return false;
    }

    static void resetRunForMap(int mapId) {
        forceExtractFlag = false;
        Snapshot s = current;
        publish(new Snapshot(
                s.captureActive, mapId, false, 0f, 0f, 0f, 0f,
                900, -1, 0, 300000, false, false, null, Collections.emptySet(),
                mapId > 0 ? ("已识别地宫 " + mapId) : "识图中…打开大地图或进入地宫",
                false, false
        ));
    }

    static void markStopped() {
        forceExtractFlag = false;
        forceReplanCallback = null;
        manualMapCallback = null;
        relocateCallback = null;
        publish(Snapshot.inactive());
    }

    static void publish(Snapshot next) {
        current = next;
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                l.onSnapshot(next);
            }
        });
    }
}
