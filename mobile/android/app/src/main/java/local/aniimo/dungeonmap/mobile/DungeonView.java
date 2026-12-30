package local.aniimo.dungeonmap.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathEffect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import java.util.function.Consumer;

final class DungeonView extends View {
    static final float MIN_ZOOM = 1.0f;
    static final float MAX_ZOOM = 5.0f;

    private static final int HALO_COLOR = 0xe816181d;
    private static final int ARROW_COLOR = 0xffffffff;
    private static final int BADGE_FILL = 0xff1e2025;
    private static final int BADGE_TEXT = 0xfff1f3f5;
    private static final int GOLD_COLOR = 0xfff5c04e;
    private static final int MUTED_COLOR = 0xffb0b6be;

    private static final int EXIT_EDGE_COLOR = 0xff4df5b8;
    private static final int EXIT_EDGE_HALO = 0x554df5b8;
    private static final int BOSS_EDGE_COLOR = 0xffff5263;
    private static final int BOSS_EDGE_HALO = 0x66ff5263;
    private static final int ENTRANCE_EDGE_COLOR = 0xff6ec8ff;
    private static final int ENTRANCE_EDGE_HALO = 0x446ec8ff;
    private static final int DYNAMIC_LOOT_COLOR = 0xff3ef5b8;
    private static final int DYNAMIC_EXTRACT_COLOR = 0xffffc24d;
    private static final int PLAYER_DOT_COLOR = 0xff3df5ff;
    private static final int PLAYER_CONE_COLOR = 0x66ffe066;

    private final MapRepository repo;
    private final SharedPreferences prefs;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint routePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint playerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path routePath = new Path();
    private final Path arrowPath = new Path();
    private final Path pointerPath = new Path();
    private final RectF rect = new RectF();
    private final float[] placedEdgeX = new float[24];
    private final float[] placedEdgeY = new float[24];
    private final PathEffect pinDash;
    private final PathEffect trailDash;
    private final float dp1, dp2, dp3, dp4, dp5, dp8, dp9, dp11, dp12, dp13, dp16, dp17, dp18, dp23, dp26, dp35, dp48;
    private final ScaleGestureDetector zoom;

    private MapRepository.Dungeon map;
    private Bitmap bitmap;
    private boolean failed = false, moved = false, multi = false, loadedWireframe = false;
    private boolean followPaused = false, outerInitialFocused = false;
    private LiveTrackingState.Snapshot liveSnapshot = LiveTrackingState.Snapshot.inactive();
    private int pointer = -1, generation = 0;
    private float scale = 1, fitScale = 1, tx = 0, ty = 0, lastX, lastY, startX, startY;
    private long started;
    private final int slop;
    private Runnable tap;
    private Consumer<Float> zoomListener;

    DungeonView(Context c) {
        super(c);
        repo = MapRepository.get(c);
        prefs = MapRepository.prefs(c);
        setFocusable(true);
        setClickable(true);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        dp1 = Ui.dp(c, 1);
        dp2 = Ui.dp(c, 2);
        dp3 = Ui.dp(c, 3);
        dp4 = Ui.dp(c, 4);
        dp5 = Ui.dp(c, 5);
        dp8 = Ui.dp(c, 8);
        dp9 = Ui.dp(c, 9);
        dp11 = Ui.dp(c, 11);
        dp12 = Ui.dp(c, 12);
        dp13 = Ui.dp(c, 13);
        dp16 = Ui.dp(c, 16);
        dp17 = Ui.dp(c, 17);
        dp18 = Ui.dp(c, 18);
        dp23 = Ui.dp(c, 23);
        dp26 = Ui.dp(c, 26);
        dp35 = Ui.dp(c, 35);
        dp48 = Ui.dp(c, 48);
        pinDash = new DashPathEffect(new float[]{dp2, dp2}, 0);
        trailDash = new DashPathEffect(new float[]{dp4, dp3}, 0);

        routePaint.setStyle(Paint.Style.STROKE);
        routePaint.setStrokeJoin(Paint.Join.ROUND);
        routePaint.setStrokeCap(Paint.Cap.ROUND);
        badgePaint.setTextAlign(Paint.Align.CENTER);
        badgePaint.setFakeBoldText(true);
        badgePaint.setTextSize(dp9);

        setContentDescription("地宫地图。拖动移动、双指缩放。");
        zoom = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector d) {
                multi = true;
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector d) {
                float next = Math.max(fitScale * 0.8f, Math.min(fitScale * MAX_ZOOM, scale * d.getScaleFactor()));
                tx = d.getFocusX() - (d.getFocusX() - tx) * next / scale;
                ty = d.getFocusY() - (d.getFocusY() - ty) * next / scale;
                scale = next;
                limitPan();
                invalidate();
                notifyZoomChanged();
                return true;
            }
        });
        reload();
    }

    void setOnZoomChangedListener(Consumer<Float> listener) {
        zoomListener = listener;
    }

    float getZoomMultiplier() {
        if (fitScale <= 0f) return MIN_ZOOM;
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, scale / fitScale));
    }

    void setZoomMultiplier(float multiplier) {
        if (map == null || getWidth() == 0 || getHeight() == 0 || fitScale <= 0f) return;
        float clamped = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, multiplier));
        float next = fitScale * clamped;
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        tx = cx - (cx - tx) * next / scale;
        ty = cy - (cy - ty) * next / scale;
        scale = next;
        limitPan();
        invalidate();
    }

    private void notifyZoomChanged() {
        if (zoomListener != null) {
            zoomListener.accept(getZoomMultiplier());
        }
    }

    void onTap(Runnable callback) {
        tap = callback;
        setContentDescription("地宫地图。单击收起、拖动移动、双指缩放。");
    }

    int currentMapId() {
        return map != null ? map.id : -1;
    }

    boolean isOuterIsland() {
        return map != null && map.outerIsland;
    }

    void reload() {
        MapRepository.Dungeon next = repo.selected();
        boolean wantWire = !next.outerIsland && prefs.getBoolean("wireframe", true);
        if (map == null || next.id != map.id || wantWire != loadedWireframe) {
            boolean mapChanged = map == null || next.id != map.id;
            map = next;
            loadedWireframe = wantWire;
            if (mapChanged) outerInitialFocused = false;
            bitmap = null;
            failed = false;
            int token = ++generation;
            if (mapChanged) fit();
            repo.bitmap(next, false, wantWire, b -> {
                if (token == generation) {
                    bitmap = b;
                    failed = b == null;
                    invalidate();
                }
            });
        }
        invalidate();
    }

    void focusOuterIslandOnPlayer() {
        if (map == null || !map.outerIsland || !liveSnapshot.hasPosition
                || liveSnapshot.matchedMapId != map.id || getWidth() == 0 || getHeight() == 0) {
            return;
        }
        float px = liveSnapshot.playerX;
        float py = liveSnapshot.playerY;
        float[] targetBounds = null;
        for (float[] ab : map.areaBounds) {
            if (px >= ab[0] && px <= ab[2] && py >= ab[1] && py <= ab[3]) {
                targetBounds = ab;
                break;
            }
        }
        if (fitScale <= 0f) {
            float[] b = map.viewBounds;
            fitScale = Math.max(.01f, Math.min((getWidth() - dp26) / (b[2] - b[0]), (getHeight() - dp26) / (b[3] - b[1])));
        }
        float desiredScale;
        if (targetBounds != null) {
            float iw = Math.max(400f, targetBounds[2] - targetBounds[0]);
            float ih = Math.max(400f, targetBounds[3] - targetBounds[1]);
            desiredScale = Math.min((getWidth() - dp26) / iw, (getHeight() - dp26) / ih);
        } else {
            desiredScale = fitScale * 3.0f;
        }
        scale = Math.max(fitScale, Math.min(fitScale * MAX_ZOOM, desiredScale));
        tx = getWidth() / 2f - px * scale;
        ty = getHeight() / 2f - py * scale;
        limitPan();
        outerInitialFocused = true;
        followPaused = false;
        invalidate();
        notifyZoomChanged();
    }

    void onTrackingUpdated(LiveTrackingState.Snapshot s) {
        liveSnapshot = s != null ? s : LiveTrackingState.Snapshot.inactive();
        if (map != null && liveSnapshot.hasPosition && liveSnapshot.matchedMapId == map.id
            && getWidth() > 0 && getHeight() > 0) {
            if (map.outerIsland && !outerInitialFocused) {
                focusOuterIslandOnPlayer();
                return;
            }
            if (prefs.getBoolean("tracking.follow", true) && !followPaused && getZoomMultiplier() > 1.15f) {
                tx = getWidth() / 2f - liveSnapshot.playerX * scale;
                ty = getHeight() / 2f - liveSnapshot.playerY * scale;
                limitPan();
            }
        }
        invalidate();
    }

    void recenterOnPlayer() {
        followPaused = false;
        if (map != null && liveSnapshot.hasPosition && liveSnapshot.matchedMapId == map.id
            && getWidth() > 0 && getHeight() > 0 && fitScale > 0f) {
            if (map.outerIsland) {
                focusOuterIslandOnPlayer();
                return;
            }
            if (getZoomMultiplier() < 1.3f) {
                scale = Math.min(fitScale * MAX_ZOOM, fitScale * 2.2f);
                notifyZoomChanged();
            }
            tx = getWidth() / 2f - liveSnapshot.playerX * scale;
            ty = getHeight() / 2f - liveSnapshot.playerY * scale;
            limitPan();
            invalidate();
        } else {
            fit();
        }
    }

    void fit() {
        if (map == null || getWidth() == 0 || getHeight() == 0) return;
        followPaused = false;
        float[] b = map.viewBounds;
        fitScale = Math.max(.01f, Math.min((getWidth() - dp26) / (b[2] - b[0]), (getHeight() - dp26) / (b[3] - b[1])));
        scale = fitScale;
        tx = (getWidth() - (b[0] + b[2]) * scale) / 2;
        ty = (getHeight() - (b[1] + b[3]) * scale) / 2;
        invalidate();
        notifyZoomChanged();
    }

    private void limitPan() {
        float[] b = map.bounds;
        tx = Math.max(dp35 - b[2] * scale, Math.min(getWidth() - dp35 - b[0] * scale, tx));
        ty = Math.max(dp35 - b[3] * scale, Math.min(getHeight() - dp35 - b[1] * scale, ty));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (map == null || w == 0 || h == 0) return;
        if (ow == 0 || oh == 0 || scale <= 0f || fitScale <= 0f) {
            fit();
            return;
        }
        float mapCenterX = (ow / 2f - tx) / scale;
        float mapCenterY = (oh / 2f - ty) / scale;
        float[] b = map.viewBounds;
        fitScale = Math.max(.01f, Math.min((w - dp26) / (b[2] - b[0]), (h - dp26) / (b[3] - b[1])));
        scale = Math.max(fitScale * 0.8f, Math.min(fitScale * MAX_ZOOM, scale));
        tx = w / 2f - mapCenterX * scale;
        ty = h / 2f - mapCenterY * scale;
        limitPan();
        invalidate();
        notifyZoomChanged();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (map == null) return;
        paint.setStyle(Paint.Style.FILL);
        paint.setPathEffect(null);
        paint.setAlpha(255);
        if (bitmap == null) {
            paint.setTextSize(dp13);
            paint.setColor(MUTED_COLOR);
            paint.setTextAlign(Paint.Align.CENTER);
            c.drawText(failed ? "地图无法加载，请重新打开 App" : "正在加载地图…", getWidth() / 2f, getHeight() / 2f, paint);
            return;
        }
        rect.set(tx, ty, tx + map.width * scale, ty + map.height * scale);
        c.drawBitmap(bitmap, null, rect, paint);

        int difficulty = prefs.getInt("difficulty", 6);
        boolean supplements = prefs.getBoolean("supplements", true);
        boolean routeEnabled = prefs.getBoolean("route.enabled", true);
        int routeIndex = prefs.getInt("route.index", 0);
        boolean useDynamic = routeEnabled
            && prefs.getBoolean("tracking.dynamic_route", true)
            && liveSnapshot.captureActive
            && liveSnapshot.matchedMapId == map.id
            && liveSnapshot.plan != null
            && liveSnapshot.plan.points.length >= 4;
        DynamicRouter.Plan dynPlan = useDynamic ? liveSnapshot.plan : null;
        MapRepository.Route route = (!useDynamic && routeEnabled) ? map.routes.get(routeIndex) : null;

        if (dynPlan != null) {
            paintPolylineWithArrows(c, dynPlan.points, dynPlan.extracting ? DYNAMIC_EXTRACT_COLOR : DYNAMIC_LOOT_COLOR);
        } else if (route != null) {
            paintRoute(c, route);
        }

        for (MapRepository.Pin p : map.pins) {
            if (!(difficulty == 6 ? p.chaos : p.nightmare)
                || (!supplements && p.supplement)
                || (!map.outerIsland && !prefs.getBoolean("category." + p.category, true))) {
                continue;
            }
            float x = tx + p.x * scale, y = ty + p.y * scale;
            boolean chest = p.category.startsWith("chest_");
            boolean randomKey = "key_random".equals(p.category);
            boolean major = p.category.equals("egg") || p.category.equals("entrance")
                || p.category.equals("exit") || p.category.equals("boat");
            boolean subtleGold = loadedWireframe && p.category.equals("chest_gold");
            float size = major ? (map.outerIsland ? dp26 : dp23) : (randomKey ? dp16 : (subtleGold ? dp12 : dp17));
            if (x < -size || y < -size || x > getWidth() + size || y > getHeight() + size) continue;
            Bitmap icon = repo.icons.get(p.icon);
            if (icon != null) {
                float ratio = Math.min(size / icon.getWidth(), size / icon.getHeight());
                float w = icon.getWidth() * ratio, h = icon.getHeight() * ratio;
                rect.set(x - w / 2, y - h / 2, x + w / 2, y + h / 2);
                c.drawBitmap(icon, null, rect, paint);
            }
            int color = p.category.equals("chest_gold") ? GOLD_COLOR : 0xff9eddf2;
            if (chest) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp1);
                paint.setColor(color);
                c.drawCircle(x, y, size / 2 + dp1, paint);
                paint.setStyle(Paint.Style.FILL);
            }
            if (randomKey) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setPathEffect(pinDash);
                paint.setStrokeWidth(dp1 * 1.4f);
                paint.setColor(GOLD_COLOR);
                c.drawCircle(x, y, size / 2 + dp2, paint);
                paint.setPathEffect(null);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xe616181d);
                rect.set(x + dp2, y + dp2, x + dp2 + dp12, y + dp2 + dp11);
                c.drawRoundRect(rect, dp3, dp3, paint);
                paint.setColor(GOLD_COLOR);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(dp8);
                c.drawText("随", x + dp2 + dp12 * 0.5f, y + dp2 + dp11 - dp2, paint);
            }
            if (p.supplement) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setPathEffect(pinDash);
                paint.setStrokeWidth(dp1);
                paint.setColor(color);
                c.drawCircle(x, y, size / 2 + dp3, paint);
                paint.setPathEffect(null);
                paint.setStyle(Paint.Style.FILL);
            }
            if (chest && p.floor == 2 && (!loadedWireframe || getZoomMultiplier() >= 1.8f)) {
                paint.setColor(BADGE_FILL);
                rect.set(x + dp2, y + dp3, x + dp2 + dp16, y + dp3 + dp11);
                c.drawRoundRect(rect, dp3, dp3, paint);
                paint.setColor(BADGE_TEXT);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(dp8);
                c.drawText("2F", x + dp2 + dp8, y + dp3 + dp11 - dp2, paint);
            }
        }

        if (dynPlan != null) {
            paintDynamicStops(c, dynPlan);
        } else if (route != null) {
            paintRouteStops(c, route);
        }

        paintEdgeIndicators(c, difficulty, supplements);

        if (liveSnapshot.matchedMapId == map.id && liveSnapshot.trailPoints != null
            && liveSnapshot.trailPoints.length >= 4) {
            float[] tp = liveSnapshot.trailPoints;
            routePath.reset();
            routePath.moveTo(tx + tp[0] * scale, ty + tp[1] * scale);
            for (int i = 2; i < tp.length; i += 2) {
                routePath.lineTo(tx + tp[i] * scale, ty + tp[i + 1] * scale);
            }
            playerPaint.setStyle(Paint.Style.STROKE);
            playerPaint.setStrokeCap(Paint.Cap.ROUND);
            playerPaint.setStrokeJoin(Paint.Join.ROUND);
            playerPaint.setStrokeWidth(dp2);
            playerPaint.setPathEffect(trailDash);
            playerPaint.setColor(0x993df5ff);
            c.drawPath(routePath, playerPaint);
            playerPaint.setPathEffect(null);
            playerPaint.setStyle(Paint.Style.FILL);
        }

        if (liveSnapshot.hasPosition && liveSnapshot.matchedMapId == map.id) {
            paintPlayerMarker(c, liveSnapshot.playerX, liveSnapshot.playerY, liveSnapshot.headingDeg);
        }
    }

    private static boolean isKeyEdgeCategory(String cat) {
        return "exit".equals(cat)
            || "entrance".equals(cat)
            || "boat".equals(cat)
            || "stellarys_boss".equals(cat)
            || "rock_boss".equals(cat)
            || "raye_boss".equals(cat);
    }

    private static int edgeColor(String cat) {
        if ("exit".equals(cat) || "boat".equals(cat)) return EXIT_EDGE_COLOR;
        if ("entrance".equals(cat)) return ENTRANCE_EDGE_COLOR;
        return BOSS_EDGE_COLOR;
    }

    private static int edgeHalo(String cat) {
        if ("exit".equals(cat) || "boat".equals(cat)) return EXIT_EDGE_HALO;
        if ("entrance".equals(cat)) return ENTRANCE_EDGE_HALO;
        return BOSS_EDGE_HALO;
    }

    private void paintEdgeIndicators(Canvas c, int difficulty, boolean supplements) {
        int vw = getWidth(), vh = getHeight();
        if (vw < dp48 || vh < dp48) return;
        float cx = vw / 2f, cy = vh / 2f;
        float pad = dp18;
        float minX = pad, maxX = vw - pad;
        float minY = pad, maxY = vh - pad;
        float halfW = Math.max(1f, cx - pad);
        float halfH = Math.max(1f, cy - pad);
        int placedCount = 0;

        for (MapRepository.Pin p : map.pins) {
            if (!isKeyEdgeCategory(p.category)) continue;
            if (!(difficulty == 6 ? p.chaos : p.nightmare)
                || (!supplements && p.supplement)
                || (!map.outerIsland && !prefs.getBoolean("category." + p.category, true))) {
                continue;
            }
            float[] vb = map.viewBounds;
            if (p.x < vb[0] - 40f || p.x > vb[2] + 40f || p.y < vb[1] - 40f || p.y > vb[3] + 40f) {
                continue;
            }
            float px = tx + p.x * scale;
            float py = ty + p.y * scale;
            // Already visible inside viewport
            if (px >= dp12 && px <= vw - dp12 && py >= dp12 && py <= vh - dp12) continue;

            float dx = px - cx;
            float dy = py - cy;
            float dist = (float) Math.hypot(dx, dy);
            if (dist <= 0.001f) continue;

            float ux = dx / dist;
            float uy = dy / dist;

            float txEdge = Math.abs(dx) > 0.001f ? halfW / Math.abs(dx) : Float.POSITIVE_INFINITY;
            float tyEdge = Math.abs(dy) > 0.001f ? halfH / Math.abs(dy) : Float.POSITIVE_INFINITY;
            float t = Math.min(txEdge, tyEdge);
            if (!Float.isFinite(t) || t <= 0f) continue;

            float ex = Math.max(minX, Math.min(maxX, cx + dx * t));
            float ey = Math.max(minY, Math.min(maxY, cy + dy * t));

            // Simple de-overlap along the clamped border tangent
            if (placedCount < placedEdgeX.length) {
                boolean horizontalEdge = (tyEdge < txEdge);
                for (int attempt = 0; attempt < 4; attempt++) {
                    boolean overlapped = false;
                    for (int j = 0; j < placedCount; j++) {
                        if (Math.hypot(ex - placedEdgeX[j], ey - placedEdgeY[j]) < dp23) {
                            overlapped = true;
                            float shift = (attempt % 2 == 0 ? 1f : -1f) * dp23 * (1 + attempt / 2);
                            if (horizontalEdge) {
                                ex = Math.max(minX, Math.min(maxX, ex + shift));
                            } else {
                                ey = Math.max(minY, Math.min(maxY, ey + shift));
                            }
                            break;
                        }
                    }
                    if (!overlapped) break;
                }
                placedEdgeX[placedCount] = ex;
                placedEdgeY[placedCount] = ey;
                placedCount++;
            }

            int color = edgeColor(p.category);
            int halo = edgeHalo(p.category);

            // Outer glow halo
            edgePaint.setStyle(Paint.Style.FILL);
            edgePaint.setColor(halo);
            c.drawCircle(ex, ey, dp16, edgePaint);

            // Directional pointer triangle protruding outward toward the off-screen pin
            float perpX = -uy, perpY = ux;
            float tipX = ex + ux * (dp12 + dp5 + dp1);
            float tipY = ey + uy * (dp12 + dp5 + dp1);
            float baseX = ex + ux * (dp11 - dp1);
            float baseY = ey + uy * (dp11 - dp1);
            pointerPath.reset();
            pointerPath.moveTo(tipX, tipY);
            pointerPath.lineTo(baseX + perpX * dp5, baseY + perpY * dp5);
            pointerPath.lineTo(baseX - perpX * dp5, baseY - perpY * dp5);
            pointerPath.close();
            edgePaint.setColor(color);
            c.drawPath(pointerPath, edgePaint);

            // Dark badge circle + highlighted stroke ring
            edgePaint.setStyle(Paint.Style.FILL);
            edgePaint.setColor(HALO_COLOR);
            c.drawCircle(ex, ey, dp12, edgePaint);
            edgePaint.setStyle(Paint.Style.STROKE);
            edgePaint.setStrokeWidth(dp2);
            edgePaint.setColor(color);
            c.drawCircle(ex, ey, dp12, edgePaint);

            // Icon inside badge
            Bitmap icon = repo.icons.get(p.icon);
            if (icon != null) {
                float ratio = Math.min(dp16 / icon.getWidth(), dp16 / icon.getHeight());
                float w = icon.getWidth() * ratio, h = icon.getHeight() * ratio;
                rect.set(ex - w / 2f, ey - h / 2f, ex + w / 2f, ey + h / 2f);
                c.drawBitmap(icon, null, rect, paint);
            }
        }
    }

    private void strokePolyline(Canvas c, float[] flat, int color, PathEffect dash) {
        if (flat == null || flat.length < 4) return;
        routePath.reset();
        routePath.moveTo(tx + flat[0] * scale, ty + flat[1] * scale);
        for (int i = 2; i < flat.length; i += 2) {
            routePath.lineTo(tx + flat[i] * scale, ty + flat[i + 1] * scale);
        }
        routePaint.setPathEffect(dash);
        routePaint.setColor(HALO_COLOR);
        routePaint.setStrokeWidth(dp5);
        c.drawPath(routePath, routePaint);
        routePaint.setColor(color);
        routePaint.setStrokeWidth(dp2 * 1.15f);
        c.drawPath(routePath, routePaint);
        routePaint.setPathEffect(null);
    }

    private void paintRoute(Canvas c, MapRepository.Route route) {
        paintPolylineWithArrows(c, route.points, route.color);
    }

    private void paintPolylineWithArrows(Canvas c, float[] pts, int color) {
        strokePolyline(c, pts, color, null);

        // Direction chevrons follow the polyline's travel order, including backtracking.
        if (pts.length >= 4) {
            float untilArrow = dp35;
            routePaint.setColor(ARROW_COLOR);
            routePaint.setStrokeWidth(dp1 * 1.8f);
            for (int i = 2; i < pts.length; i += 2) {
                float ax = tx + pts[i - 2] * scale, ay = ty + pts[i - 1] * scale;
                float bx = tx + pts[i] * scale, by = ty + pts[i + 1] * scale;
                float dx = bx - ax, dy = by - ay;
                float length = (float) Math.hypot(dx, dy);
                if (length <= 0.001f) continue;
                float ux = dx / length, uy = dy / length;
                while (untilArrow < length) {
                    float cx = ax + ux * untilArrow;
                    float cy = ay + uy * untilArrow;
                    float px = -uy, py = ux;
                    arrowPath.reset();
                    arrowPath.moveTo(cx - ux * dp4 + px * dp4 * 0.75f, cy - uy * dp4 + py * dp4 * 0.75f);
                    arrowPath.lineTo(cx, cy);
                    arrowPath.lineTo(cx - ux * dp4 - px * dp4 * 0.75f, cy - uy * dp4 - py * dp4 * 0.75f);
                    c.drawPath(arrowPath, routePaint);
                    untilArrow += dp48;
                }
                untilArrow -= length;
            }
        }
    }

    private void paintDynamicStops(Canvas c, DynamicRouter.Plan plan) {
        int color = plan.extracting ? DYNAMIC_EXTRACT_COLOR : DYNAMIC_LOOT_COLOR;
        for (int i = 0; i < plan.stops.size(); i++) {
            DynamicRouter.Stop stop = plan.stops.get(i);
            boolean visited = liveSnapshot.visitedRooms.contains(stop.roomId);
            String label = visited ? "✓" : (i == plan.stops.size() - 1 ? "出" : String.valueOf(i + 1));
            drawBadge(c, tx + stop.x * scale + dp11, ty + stop.y * scale - dp11,
                label, visited ? 0xaa8aa8b0 : color, visited ? 0xaa8aa8b0 : BADGE_TEXT);
        }
    }

    private void paintPlayerMarker(Canvas c, float mapX, float mapY, float headingDeg) {
        float px = tx + mapX * scale;
        float py = ty + mapY * scale;
        if (px < -dp48 || py < -dp48 || px > getWidth() + dp48 || py > getHeight() + dp48) return;

        // Directional vision cone (+/-26 deg) rotated to headingDeg
        float coneR = dp26;
        rect.set(px - coneR, py - coneR, px + coneR, py + coneR);
        playerPaint.setStyle(Paint.Style.FILL);
        playerPaint.setColor(PLAYER_CONE_COLOR);
        c.drawArc(rect, headingDeg - 26f, 52f, true, playerPaint);

        // Soft outer halo
        playerPaint.setColor(0x553df5ff);
        c.drawCircle(px, py, dp11, playerPaint);

        // Crisp dark outline + cyan dot
        playerPaint.setColor(0xf016181d);
        c.drawCircle(px, py, dp5 + dp2, playerPaint);
        playerPaint.setColor(PLAYER_DOT_COLOR);
        c.drawCircle(px, py, dp5, playerPaint);
        playerPaint.setColor(0xffffffff);
        c.drawCircle(px, py, dp2, playerPaint);
    }

    private void drawBadge(Canvas c, float x, float y, String text, int strokeColor, int textColor) {
        if (x < -dp16 || y < -dp16 || x > getWidth() + dp16 || y > getHeight() + dp16) return;
        badgePaint.setStyle(Paint.Style.FILL);
        badgePaint.setColor(BADGE_FILL);
        c.drawCircle(x, y, dp9, badgePaint);
        badgePaint.setStyle(Paint.Style.STROKE);
        badgePaint.setStrokeWidth(dp1 * 1.4f);
        badgePaint.setColor(strokeColor);
        c.drawCircle(x, y, dp9, badgePaint);
        badgePaint.setStyle(Paint.Style.FILL);
        badgePaint.setColor(textColor);
        float textY = y - (badgePaint.descent() + badgePaint.ascent()) / 2f;
        c.drawText(text, x, textY, badgePaint);
    }

    private void paintRouteStops(Canvas c, MapRepository.Route route) {
        for (int i = 0; i < route.stops.size(); i++) {
            MapRepository.RouteStop stop = route.stops.get(i);
            drawBadge(c, tx + stop.x * scale + dp11, ty + stop.y * scale - dp11,
                String.valueOf(i + 1), route.color, BADGE_TEXT);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        zoom.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                pointer = e.getPointerId(0);
                lastX = startX = e.getX();
                lastY = startY = e.getY();
                moved = false;
                multi = false;
                started = e.getEventTime();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                multi = true;
                return true;
            case MotionEvent.ACTION_MOVE:
                int index = e.findPointerIndex(pointer);
                if (index < 0) return true;
                float x = e.getX(index), y = e.getY(index);
                if (Math.hypot(x - startX, y - startY) > slop) moved = true;
                if (!zoom.isInProgress() && (moved || multi)) {
                    followPaused = true;
                    tx += x - lastX;
                    ty += y - lastY;
                    limitPan();
                    invalidate();
                }
                lastX = x;
                lastY = y;
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                multi = true;
                if (e.getPointerId(e.getActionIndex()) == pointer) {
                    int next = e.getActionIndex() == 0 ? 1 : 0;
                    pointer = e.getPointerId(next);
                    lastX = e.getX(next);
                    lastY = e.getY(next);
                }
                return true;
            case MotionEvent.ACTION_UP:
                getParent().requestDisallowInterceptTouchEvent(false);
                pointer = -1;
                if (!moved && !multi && e.getEventTime() - started < 450) performClick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                pointer = -1;
                multi = true;
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            default:
                return true;
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        if (tap != null) tap.run();
        return true;
    }
}
