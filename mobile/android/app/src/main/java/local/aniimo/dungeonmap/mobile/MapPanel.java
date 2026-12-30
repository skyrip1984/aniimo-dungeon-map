package local.aniimo.dungeonmap.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.Locale;
import java.util.function.Consumer;

final class MapPanel extends FrameLayout {
    private static final int MIN_OPACITY = 20;
    private static final int MAX_OPACITY = 100;
    private static final int DEFAULT_OPACITY = 80;

    interface WindowController {
        void onMoveStart();
        void onMoveBy(int dx, int dy);
        void onMoveEnd();
        void onResizeStart();
        void onResizeBy(int dw, int dh);
        void onResizeEnd();
    }

    /** Crisp NW <-> SE resize arrow; switches to gold 4-way move crosshair on long-press. */
    private static final class ResizeArrowView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float halfLen, headLen, haloWidth, fgWidth;
        private boolean moveMode = false;

        ResizeArrowView(Context c) {
            super(c);
            halfLen = Ui.dp(c, 6.5f);
            headLen = Ui.dp(c, 5.0f);
            haloWidth = Ui.dp(c, 3.8f);
            fgWidth = Ui.dp(c, 2.0f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            setBackground(null);
            setClickable(true);
            setFocusable(true);
            setContentDescription("直接拖动调整浮窗大小，长按0.3秒后拖动移动整个浮窗");
        }

        void setMoveMode(boolean move) {
            if (moveMode != move) {
                moveMode = move;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;

            path.reset();
            if (!moveMode) {
                float x1 = cx - halfLen, y1 = cy - halfLen;
                float x2 = cx + halfLen, y2 = cy + halfLen;
                // Diagonal shaft
                path.moveTo(x1, y1);
                path.lineTo(x2, y2);
                // NW arrowhead (↖)
                path.moveTo(x1 + headLen, y1);
                path.lineTo(x1, y1);
                path.lineTo(x1, y1 + headLen);
                // SE arrowhead (↘)
                path.moveTo(x2 - headLen, y2);
                path.lineTo(x2, y2);
                path.lineTo(x2, y2 - headLen);
            } else {
                float arm = halfLen * 1.1f;
                float ah = headLen * 0.72f;
                // Horizontal shaft
                path.moveTo(cx - arm, cy);
                path.lineTo(cx + arm, cy);
                // Vertical shaft
                path.moveTo(cx, cy - arm);
                path.lineTo(cx, cy + arm);
                // Left arrowhead
                path.moveTo(cx - arm + ah, cy - ah * 0.7f);
                path.lineTo(cx - arm, cy);
                path.lineTo(cx - arm + ah, cy + ah * 0.7f);
                // Right arrowhead
                path.moveTo(cx + arm - ah, cy - ah * 0.7f);
                path.lineTo(cx + arm, cy);
                path.lineTo(cx + arm - ah, cy + ah * 0.7f);
                // Up arrowhead
                path.moveTo(cx - ah * 0.7f, cy - arm + ah);
                path.lineTo(cx, cy - arm);
                path.lineTo(cx + ah * 0.7f, cy - arm + ah);
                // Down arrowhead
                path.moveTo(cx - ah * 0.7f, cy + arm - ah);
                path.lineTo(cx, cy + arm);
                path.lineTo(cx + ah * 0.7f, cy + arm - ah);
            }

            Ui.Palette p = Ui.palette(getContext());
            paint.setColor(p.halo);
            paint.setStrokeWidth(haloWidth);
            c.drawPath(path, paint);

            paint.setColor(moveMode ? p.gold : p.accent);
            paint.setStrokeWidth(fgWidth);
            c.drawPath(path, paint);
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }

    /** Lightweight vertical slider: bottom = MIN_ZOOM, top = MAX_ZOOM. */
    private static final class VerticalZoomSlider extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float trackHalf, thumbR, padV;
        private final int slop;
        private float value = DungeonView.MIN_ZOOM;
        private float downY;
        private boolean dragged;
        private Consumer<Float> listener;

        VerticalZoomSlider(Context c) {
            super(c);
            trackHalf = Ui.dp(c, 1.5f);
            thumbR = Ui.dp(c, 6.5f);
            padV = Ui.dp(c, 10);
            slop = ViewConfiguration.get(c).getScaledTouchSlop();
            trackPaint.setStrokeCap(Paint.Cap.ROUND);
            trackPaint.setStrokeWidth(trackHalf * 2f);
            setFocusable(true);
            setClickable(true);
            setContentDescription("纵向地图缩放滑块");
        }

        void setOnValueChangedListener(Consumer<Float> l) {
            listener = l;
        }

        void setValue(float v) {
            float clamped = Math.max(DungeonView.MIN_ZOOM, Math.min(DungeonView.MAX_ZOOM, v));
            if (Math.abs(clamped - value) > 0.001f) {
                value = clamped;
                invalidate();
            }
        }

        private float frac() {
            return (value - DungeonView.MIN_ZOOM) / (DungeonView.MAX_ZOOM - DungeonView.MIN_ZOOM);
        }

        @Override
        protected void onDraw(Canvas c) {
            super.onDraw(c);
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= padV * 2f) return;
            float cx = w / 2f;
            float top = padV;
            float bottom = h - padV;
            float thumbY = bottom - frac() * (bottom - top);

            Ui.Palette p = Ui.palette(getContext());
            trackPaint.setColor(p.divider);
            c.drawLine(cx, top, cx, bottom, trackPaint);

            trackPaint.setColor(p.accent);
            c.drawLine(cx, thumbY, cx, bottom, trackPaint);

            thumbPaint.setStyle(Paint.Style.FILL);
            thumbPaint.setColor(p.accent);
            c.drawCircle(cx, thumbY, thumbR, thumbPaint);
            thumbPaint.setStyle(Paint.Style.STROKE);
            thumbPaint.setStrokeWidth(trackHalf);
            thumbPaint.setColor(p.pillBg);
            c.drawCircle(cx, thumbY, thumbR, thumbPaint);
        }

        private void updateFromY(float y) {
            float top = padV;
            float len = Math.max(1f, getHeight() - padV * 2f);
            float f = 1f - Math.max(0f, Math.min(1f, (y - top) / len));
            value = DungeonView.MIN_ZOOM + f * (DungeonView.MAX_ZOOM - DungeonView.MIN_ZOOM);
            invalidate();
            if (listener != null) listener.accept(value);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    downY = e.getY();
                    dragged = false;
                    updateFromY(e.getY());
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(e.getY() - downY) > slop) dragged = true;
                    updateFromY(e.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                    getParent().requestDisallowInterceptTouchEvent(false);
                    if (!dragged) performClick();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    getParent().requestDisallowInterceptTouchEvent(false);
                    return true;
                default:
                    return true;
            }
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }

    private final SharedPreferences prefs;
    private final DungeonView map;
    private final HorizontalScrollView topBarScroll;
    private final LinearLayout topBar;
    private int topControlInsetPx = 0;
    private final LinearLayout liveStrip;
    private final TextView liveStatusText, dragGrip, pickerGrip, pickerTitle;
    private final Button trackBtn, extractBtn, recenterBtn, choose, fit, pickerBack;
    private final LockIconView lockBtn;
    private final LinearLayout verticalZoomCol;
    private final LinearLayout opacityBar;
    private final ResizeArrowView resizeHandle;
    private final LinearLayout pickerContainer;
    private final FrameLayout pickerSlot;
    private final TextView opacityLabel, zoomLabel;
    private final Button routeBtn, wireBtn, collapse;
    private final SeekBar opacitySlider;
    private final VerticalZoomSlider zoomSlider;
    private boolean picking = false;
    private boolean locked = false;
    private boolean updatingSlider = false;
    private boolean updatingZoom = false;
    private boolean captureActive = false;
    private boolean lastExtractForce = false;
    private boolean lastPlanExtracting = false;
    private boolean lastMinimapOccluded = false;
    private Consumer<Boolean> pickingListener;
    private WindowController windowController;
    private Runnable trackToggle;

    void onPickingChanged(Consumer<Boolean> listener) {
        pickingListener = listener;
    }

    void setWindowController(WindowController controller) {
        windowController = controller;
    }

    void setTrackToggle(Runnable toggle) {
        trackToggle = toggle;
    }

    MapPanel(Context c, Runnable close, Runnable lockToggle) {
        super(c);
        prefs = MapRepository.prefs(c);
        if (prefs.getInt("wireframe_default_ver", 0) < 2) {
            prefs.edit().putBoolean("wireframe", true).putInt("wireframe_default_ver", 2).apply();
        }
        Ui.Palette p = Ui.palette(c);
        int slop = ViewConfiguration.get(c).getScaledTouchSlop();

        // Layer 0: Full-bleed pure transparent map viewport
        map = new DungeonView(c);
        map.setBackgroundColor(Color.TRANSPARENT);
        map.onTap(close);
        addView(map, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // Layer 1: Compact floating top control pill (no dungeon name!)
        topBarScroll = new HorizontalScrollView(c);
        topBarScroll.setHorizontalScrollBarEnabled(false);
        topBarScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        topBarScroll.setFillViewport(false);
        topBar = Ui.row(c);
        topBar.setClickable(true);
        topBar.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), 0);
        topBar.setBackground(Ui.background(c, p.pillBg, p.pillBorder, 17));

        dragGrip = Ui.text(c, "⋮⋮", 15, p.accent);
        dragGrip.setGravity(Gravity.CENTER);
        dragGrip.setClickable(true);
        dragGrip.setFocusable(true);
        dragGrip.setContentDescription("拖动移动浮窗位置");
        dragGrip.setOnTouchListener(new OnTouchListener() {
            float startX, startY;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (windowController == null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        startX = e.getRawX();
                        startY = e.getRawY();
                        moved = false;
                        windowController.onMoveStart();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - startX;
                        float dy = e.getRawY() - startY;
                        if (Math.hypot(dx, dy) > slop) moved = true;
                        if (moved) {
                            windowController.onMoveBy(Math.round(dx), Math.round(dy));
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                        if (!moved) v.performClick();
                        windowController.onMoveEnd();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                        windowController.onMoveEnd();
                        return true;
                    default:
                        return true;
                }
            }
        });
        topBar.addView(dragGrip, new LinearLayout.LayoutParams(Ui.dp(c, 28), Ui.dp(c, 34)));

        choose = toolText(c, "重选", "重新选择地图");
        choose.setOnClickListener(v -> showPicker());
        topBar.addView(choose);

        routeBtn = toolText(c, "A后门", "切换规划路线或关闭路线");
        routeBtn.setOnClickListener(v -> cycleRoute());
        topBar.addView(routeBtn);

        wireBtn = toolText(c, "线框", "切换极简线框雷达与原版底图");
        wireBtn.setOnClickListener(v -> {
            boolean next = !prefs.getBoolean("wireframe", true);
            prefs.edit().putBoolean("wireframe", next).apply();
            refreshWireButton();
            map.reload();
        });
        topBar.addView(wireBtn);

        trackBtn = toolText(c, "追踪", "开启或关闭实时识图自动匹配与定位");
        trackBtn.setOnClickListener(v -> {
            if (trackToggle != null) trackToggle.run();
        });
        topBar.addView(trackBtn);

        lockBtn = new LockIconView(c, false);
        if (lockToggle != null) {
            lockBtn.setOnClickListener(v -> lockToggle.run());
        } else {
            lockBtn.setVisibility(View.GONE);
        }
        topBar.addView(lockBtn, new LinearLayout.LayoutParams(Ui.dp(c, 28), Ui.dp(c, 34)));

        fit = toolIcon(c, "⊞", "显示整张地图");
        fit.setOnClickListener(v -> map.fit());
        topBar.addView(fit);

        collapse = toolIcon(c, "↙", "收起小地图");
        collapse.setOnClickListener(v -> close.run());
        topBar.addView(collapse);

        topBarScroll.addView(topBar, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, Ui.dp(c, 34)));
        LayoutParams topParams = new LayoutParams(LayoutParams.WRAP_CONTENT, Ui.dp(c, 34),
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        topParams.topMargin = Ui.dp(c, 4);
        addView(topBarScroll, topParams);

        // Layer 1b: Compact live tracking status strip (visible only while capture is active)
        liveStrip = Ui.row(c);
        liveStrip.setGravity(Gravity.CENTER_VERTICAL);
        liveStrip.setPadding(Ui.dp(c, 8), 0, Ui.dp(c, 4), 0);
        liveStrip.setBackground(Ui.background(c, p.pillBg, Ui.withAlpha(p.activeGreen, 0x66), 12));
        liveStrip.setVisibility(View.GONE);

        liveStatusText = Ui.text(c, "识图中…打开大地图或进入地宫", 10, p.text);
        liveStatusText.setSingleLine(true);
        liveStrip.addView(liveStatusText, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, -1));

        recenterBtn = toolText(c, "◎", "单击回到当前人物位置，长按全图重定位");
        recenterBtn.setTextSize(14);
        recenterBtn.setOnClickListener(v -> map.recenterOnPlayer());
        recenterBtn.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            LiveTrackingState.requestGlobalRelocate();
            android.widget.Toast.makeText(c, "正在全图重定位当前地宫…", android.widget.Toast.LENGTH_SHORT).show();
            return true;
        });
        liveStrip.addView(recenterBtn, new LinearLayout.LayoutParams(Ui.dp(c, 26), Ui.dp(c, 24)));

        extractBtn = toolText(c, "撤离", "切换强制撤离路线");
        extractBtn.setTextSize(10);
        extractBtn.setOnClickListener(v -> LiveTrackingState.toggleForceExtract());
        liveStrip.addView(extractBtn, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, Ui.dp(c, 24)));

        LayoutParams liveParams = new LayoutParams(LayoutParams.WRAP_CONTENT, Ui.dp(c, 24),
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        liveParams.topMargin = Ui.dp(c, 42);
        addView(liveStrip, liveParams);

        // Layer 2: Right edge vertical zoom capsule
        verticalZoomCol = Ui.column(c);
        verticalZoomCol.setGravity(Gravity.CENTER_HORIZONTAL);
        verticalZoomCol.setPadding(0, Ui.dp(c, 5), 0, Ui.dp(c, 5));
        verticalZoomCol.setBackground(Ui.background(c, Ui.withAlpha(p.surface, 0xCC), p.pillBorder, 12));

        zoomLabel = Ui.text(c, "1.0x", 9, p.accent);
        zoomLabel.setGravity(Gravity.CENTER);
        verticalZoomCol.addView(zoomLabel, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, Ui.dp(c, 16)));

        zoomSlider = new VerticalZoomSlider(c);
        zoomSlider.setOnValueChangedListener(mult -> {
            zoomLabel.setText(formatZoom(mult));
            if (!updatingZoom) {
                map.setZoomMultiplier(mult);
            }
        });
        verticalZoomCol.addView(zoomSlider, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        map.setOnZoomChangedListener(this::syncZoomUi);

        LayoutParams zoomParams = new LayoutParams(Ui.dp(c, 28), LayoutParams.MATCH_PARENT, Gravity.RIGHT);
        zoomParams.setMargins(0, Ui.dp(c, 44), Ui.dp(c, 4), Ui.dp(c, 40));
        addView(verticalZoomCol, zoomParams);

        // Layer 3: Bottom floating opacity pill
        opacityBar = Ui.row(c);
        opacityBar.setPadding(Ui.dp(c, 10), 0, Ui.dp(c, 8), 0);
        opacityBar.setBackground(Ui.background(c, p.pillBg, p.pillBorder, 14));

        opacityLabel = Ui.text(c, "透明 80%", 10, p.muted);
        opacityBar.addView(opacityLabel, new LinearLayout.LayoutParams(Ui.dp(c, 52), -1));

        opacitySlider = new SeekBar(c);
        opacitySlider.setMax(MAX_OPACITY - MIN_OPACITY);
        opacitySlider.setContentDescription("悬浮窗透明度");
        Ui.styleSeekBar(c, opacitySlider);
        opacitySlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                int val = progress + MIN_OPACITY;
                opacityLabel.setText("透明 " + val + "%");
                if (fromUser && !updatingSlider) {
                    prefs.edit().putInt("opacity", val).apply();
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        opacityBar.addView(opacitySlider, new LinearLayout.LayoutParams(0, Ui.dp(c, 30), 1f));

        LayoutParams opParams = new LayoutParams(LayoutParams.MATCH_PARENT, Ui.dp(c, 30), Gravity.BOTTOM);
        opParams.setMargins(Ui.dp(c, 8), 0, Ui.dp(c, 42), Ui.dp(c, 4));
        addView(opacityBar, opParams);

        // Layer 4: Map picker overlay container (frosted opaque card, draggable via header)
        pickerContainer = Ui.column(c);
        pickerContainer.setBackground(Ui.background(c, p.pickerBg, p.pillBorder, 16));
        pickerContainer.setPadding(0, 0, 0, Ui.dp(c, 6));
        pickerContainer.setVisibility(View.GONE);

        LinearLayout pickerHeader = Ui.row(c);
        pickerHeader.setPadding(Ui.dp(c, 8), 0, Ui.dp(c, 4), 0);
        pickerHeader.setClickable(true);
        pickerHeader.setFocusable(true);
        pickerHeader.setContentDescription("拖动标题栏移动选图窗口");
        pickerHeader.setOnTouchListener(new OnTouchListener() {
            float startX, startY;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (windowController == null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        startX = e.getRawX();
                        startY = e.getRawY();
                        moved = false;
                        windowController.onMoveStart();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - startX;
                        float dy = e.getRawY() - startY;
                        if (Math.hypot(dx, dy) > slop) moved = true;
                        if (moved) {
                            windowController.onMoveBy(Math.round(dx), Math.round(dy));
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                        if (!moved) v.performClick();
                        windowController.onMoveEnd();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                        windowController.onMoveEnd();
                        return true;
                    default:
                        return true;
                }
            }
        });
        pickerGrip = Ui.text(c, "⋮⋮", 15, p.accent);
        pickerGrip.setGravity(Gravity.CENTER);
        pickerHeader.addView(pickerGrip, new LinearLayout.LayoutParams(Ui.dp(c, 24), -1));
        pickerTitle = Ui.text(c, "选择地图", 13, p.text);
        Ui.heading(pickerTitle);
        pickerTitle.setPadding(Ui.dp(c, 4), 0, 0, 0);
        pickerHeader.addView(pickerTitle, new LinearLayout.LayoutParams(0, -1, 1f));
        pickerBack = toolText(c, "返回", "返回地图");
        pickerBack.setOnClickListener(v -> showMap());
        pickerHeader.addView(pickerBack);
        pickerContainer.addView(pickerHeader, new LinearLayout.LayoutParams(-1, Ui.dp(c, 38)));

        pickerSlot = new FrameLayout(c);
        pickerContainer.addView(pickerSlot, new LinearLayout.LayoutParams(-1, 0, 1f));
        addView(pickerContainer, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // Layer 5: NW<->SE diagonal resize arrow (kept above both map and picker); long-press 300ms to move
        resizeHandle = new ResizeArrowView(c);
        resizeHandle.setOnTouchListener(new OnTouchListener() {
            float startX, startY;
            boolean moved, movingWindow;
            final Runnable longPress = () -> {
                if (!moved && windowController != null) {
                    movingWindow = true;
                    resizeHandle.setMoveMode(true);
                    resizeHandle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    windowController.onMoveStart();
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (windowController == null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = e.getRawX();
                        startY = e.getRawY();
                        moved = false;
                        movingWindow = false;
                        v.removeCallbacks(longPress);
                        v.postDelayed(longPress, 300L);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - startX;
                        float dy = e.getRawY() - startY;
                        if (movingWindow) {
                            windowController.onMoveBy(Math.round(dx), Math.round(dy));
                        } else {
                            if (!moved && Math.hypot(dx, dy) > slop) {
                                moved = true;
                                v.removeCallbacks(longPress);
                                windowController.onResizeStart();
                            }
                            if (moved) {
                                windowController.onResizeBy(Math.round(dx), Math.round(dy));
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.removeCallbacks(longPress);
                        if (movingWindow) {
                            windowController.onMoveEnd();
                            movingWindow = false;
                            resizeHandle.setMoveMode(false);
                        } else if (moved) {
                            windowController.onResizeEnd();
                        } else {
                            v.performClick();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.removeCallbacks(longPress);
                        if (movingWindow) {
                            windowController.onMoveEnd();
                            movingWindow = false;
                            resizeHandle.setMoveMode(false);
                        } else if (moved) {
                            windowController.onResizeEnd();
                        }
                        return true;
                    default:
                        return true;
                }
            }
        });
        LayoutParams rhParams = new LayoutParams(Ui.dp(c, 34), Ui.dp(c, 34), Gravity.BOTTOM | Gravity.RIGHT);
        rhParams.setMargins(0, 0, Ui.dp(c, 2), Ui.dp(c, 2));
        addView(resizeHandle, rhParams);

        reload();
    }

    private static String formatZoom(float mult) {
        return String.format(Locale.US, "%.1fx", mult);
    }

    private void syncZoomUi(float mult) {
        updatingZoom = true;
        zoomSlider.setValue(mult);
        zoomLabel.setText(formatZoom(mult));
        updatingZoom = false;
    }

    private Button toolText(Context c, String text, String description) {
        Button b = Ui.button(c, text);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setTextColor(Ui.palette(c).accent);
        b.setTextSize(11);
        b.setMinHeight(Ui.dp(c, 34));
        b.setMinimumHeight(Ui.dp(c, 34));
        b.setPadding(Ui.dp(c, 5), 0, Ui.dp(c, 5), 0);
        b.setContentDescription(description);
        b.setLayoutParams(new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, Ui.dp(c, 34)));
        return b;
    }

    private Button toolIcon(Context c, String text, String description) {
        Button b = Ui.button(c, text);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setTextColor(Ui.palette(c).accent);
        b.setTextSize(17);
        b.setMinHeight(Ui.dp(c, 34));
        b.setMinimumHeight(Ui.dp(c, 34));
        b.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), 0);
        b.setContentDescription(description);
        b.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(c, 28), Ui.dp(c, 34)));
        return b;
    }

    void applyTheme() {
        Context c = getContext();
        Ui.Palette p = Ui.palette(c);
        topBar.setBackground(Ui.background(c, p.pillBg, p.pillBorder, 17));
        dragGrip.setTextColor(p.accent);
        choose.setTextColor(p.accent);
        fit.setTextColor(p.accent);
        collapse.setTextColor(p.accent);
        lockBtn.invalidate();
        liveStrip.setBackground(Ui.background(c, p.pillBg, Ui.withAlpha(p.activeGreen, 0x66), 12));
        liveStatusText.setTextColor((lastMinimapOccluded || lastPlanExtracting) ? p.gold : p.text);
        recenterBtn.setTextColor(p.accent);
        extractBtn.setTextColor(lastExtractForce ? p.gold : p.accent);
        trackBtn.setTextColor(captureActive ? p.activeGreen : p.muted);
        verticalZoomCol.setBackground(Ui.background(c, Ui.withAlpha(p.surface, 0xCC), p.pillBorder, 12));
        zoomLabel.setTextColor(p.accent);
        zoomSlider.invalidate();
        opacityBar.setBackground(Ui.background(c, p.pillBg, p.pillBorder, 14));
        opacityLabel.setTextColor(p.muted);
        Ui.styleSeekBar(c, opacitySlider);
        pickerContainer.setBackground(Ui.background(c, p.pickerBg, p.pillBorder, 16));
        pickerGrip.setTextColor(p.accent);
        pickerTitle.setTextColor(p.text);
        pickerBack.setTextColor(p.accent);
        resizeHandle.invalidate();
        refreshWireButton();
        refreshRouteButton();
        updateVisibilityAndChrome();
        if (picking) {
            refreshPickerLayout();
        }
    }

    void openPicker() {
        showPicker();
    }

    private void showPicker() {
        picking = true;
        pickerSlot.removeAllViews();
        pickerSlot.addView(new MapPicker(getContext(), () -> {
            showMap();
            reload();
        }), new FrameLayout.LayoutParams(-1, -1));
        updateVisibilityAndChrome();
        if (pickingListener != null) pickingListener.accept(true);
    }

    void refreshPickerLayout() {
        if (!picking) return;
        pickerSlot.removeAllViews();
        pickerSlot.addView(new MapPicker(getContext(), () -> {
            showMap();
            reload();
        }), new FrameLayout.LayoutParams(-1, -1));
    }

    void setTopControlInset(int insetPx) {
        int next = Math.max(0, insetPx);
        int h = getHeight();
        int maxAllowed = h > Ui.dp(getContext(), 120) ? h - Ui.dp(getContext(), 120) : next;
        next = Math.min(next, maxAllowed);
        if (next == topControlInsetPx) return;
        topControlInsetPx = next;
        Context c = getContext();
        LayoutParams topParams = (LayoutParams) topBarScroll.getLayoutParams();
        if (topParams != null) {
            topParams.topMargin = Ui.dp(c, 4) + next;
        }
        LayoutParams liveParams = (LayoutParams) liveStrip.getLayoutParams();
        if (liveParams != null) {
            liveParams.topMargin = Ui.dp(c, 42) + next;
        }
        LayoutParams zoomParams = (LayoutParams) verticalZoomCol.getLayoutParams();
        if (zoomParams != null) {
            zoomParams.topMargin = Ui.dp(c, 44) + next;
        }
        requestLayout();
    }

    void showMap() {
        boolean wasPicking = picking;
        picking = false;
        pickerSlot.removeAllViews();
        updateVisibilityAndChrome();
        android.util.Log.i("AniimoOverlay", "showMap topInset=" + topControlInsetPx + " w=" + getWidth() + " h=" + getHeight());
        if (wasPicking && pickingListener != null) pickingListener.accept(false);
    }

    void setLockedUi(boolean locked) {
        this.locked = locked;
        if (locked && picking) {
            showMap();
        }
        updateVisibilityAndChrome();
    }

    private void updateVisibilityAndChrome() {
        if (locked) {
            map.setVisibility(View.VISIBLE);
            topBarScroll.setVisibility(View.GONE);
            topBar.setVisibility(View.GONE);
            liveStrip.setVisibility(View.GONE);
            verticalZoomCol.setVisibility(View.GONE);
            opacityBar.setVisibility(View.GONE);
            resizeHandle.setVisibility(View.GONE);
            pickerContainer.setVisibility(View.GONE);
            // Zero background fill and zero border when locked
            setBackground(null);
        } else if (picking) {
            map.setVisibility(View.INVISIBLE);
            topBarScroll.setVisibility(View.GONE);
            topBar.setVisibility(View.GONE);
            liveStrip.setVisibility(View.GONE);
            verticalZoomCol.setVisibility(View.GONE);
            opacityBar.setVisibility(View.GONE);
            resizeHandle.setVisibility(View.VISIBLE);
            pickerContainer.setVisibility(View.VISIBLE);
            setBackground(null);
        } else {
            boolean isOuter = MapRepository.get(getContext()).selected().outerIsland;
            map.setVisibility(View.VISIBLE);
            topBarScroll.setVisibility(View.VISIBLE);
            topBar.setVisibility(View.VISIBLE);
            routeBtn.setVisibility(isOuter ? View.GONE : View.VISIBLE);
            wireBtn.setVisibility(View.VISIBLE);
            extractBtn.setVisibility(isOuter ? View.GONE : View.VISIBLE);
            liveStrip.setVisibility(captureActive ? View.VISIBLE : View.GONE);
            verticalZoomCol.setVisibility(View.VISIBLE);
            opacityBar.setVisibility(View.VISIBLE);
            resizeHandle.setVisibility(View.VISIBLE);
            pickerContainer.setVisibility(View.GONE);
            topBarScroll.bringToFront();
            liveStrip.bringToFront();
            verticalZoomCol.bringToFront();
            opacityBar.bringToFront();
            resizeHandle.bringToFront();
            // Pure transparent behind map; faint thin outline only for unlocked resizing reference
            setBackground(Ui.background(getContext(), Color.TRANSPARENT, Ui.palette(getContext()).pillBorder, 12));
        }
    }

    float targetAlpha() {
        return targetAlpha(false);
    }

    float targetAlpha(boolean isLocked) {
        int val = Math.max(MIN_OPACITY, Math.min(MAX_OPACITY, prefs.getInt("opacity", DEFAULT_OPACITY)));
        float normal = val / 100f;
        if (isLocked && prefs.getBoolean("lock_auto_dim", true)) {
            int lockedVal = Math.max(15, Math.min(MAX_OPACITY, prefs.getInt("locked_opacity", 40)));
            return Math.min(normal, lockedVal / 100f);
        }
        return normal;
    }

    private void refreshWireButton() {
        if (wireBtn == null) return;
        Ui.Palette p = Ui.palette(getContext());
        boolean wire = prefs.getBoolean("wireframe", true);
        wireBtn.setText(wire ? "线框" : "底图");
        wireBtn.setTextColor(wire ? p.accent : p.muted);
    }

    void direction(boolean left) {
        collapse.setText(left ? "↙" : "↘");
    }

    private void cycleRoute() {
        MapRepository.RouteSet rs = MapRepository.get(getContext()).selected().routes;
        boolean enabled = prefs.getBoolean("route.enabled", true);
        int idx = prefs.getInt("route.index", 0);
        int count = rs.count();
        if (!enabled) {
            prefs.edit().putBoolean("route.enabled", true).putInt("route.index", 0).apply();
        } else if (count > 0 && idx + 1 < count) {
            prefs.edit().putInt("route.index", idx + 1).apply();
        } else {
            prefs.edit().putBoolean("route.enabled", false).apply();
        }
        refreshRouteButton();
        map.invalidate();
    }

    private void refreshRouteButton() {
        if (routeBtn == null) return;
        Ui.Palette p = Ui.palette(getContext());
        boolean enabled = prefs.getBoolean("route.enabled", true);
        if (!enabled) {
            routeBtn.setText("路线关");
            routeBtn.setTextColor(p.muted);
            return;
        }
        MapRepository.RouteSet rs = MapRepository.get(getContext()).selected().routes;
        int idx = prefs.getInt("route.index", 0);
        MapRepository.Route r = rs.get(idx);
        if (r != null) {
            routeBtn.setText(r.shortName);
            routeBtn.setTextColor(r.color);
        } else {
            routeBtn.setText("路线");
            routeBtn.setTextColor(p.accent);
        }
    }

    void onTrackingUpdated(LiveTrackingState.Snapshot s) {
        Ui.Palette p = Ui.palette(getContext());
        captureActive = s != null && s.captureActive;
        if (trackBtn != null) {
            if (captureActive && s != null && s.standby) {
                trackBtn.setText("待机中");
                trackBtn.setTextColor(p.accent);
            } else {
                trackBtn.setText(captureActive ? "追踪中" : "追踪");
                trackBtn.setTextColor(captureActive ? p.activeGreen : p.muted);
            }
        }
        if (captureActive && s != null) {
            lastMinimapOccluded = s.minimapOccluded;
            lastExtractForce = s.forceExtract;
            lastPlanExtracting = s.plan != null && s.plan.extracting;
            if (s.minimapOccluded) {
                liveStatusText.setText("请移开左上角小地图");
                liveStatusText.setTextColor(p.gold);
            } else {
                StringBuilder sb = new StringBuilder();
                if (s.remainSec >= 0) {
                    sb.append("剩").append(formatClock(s.remainSec)).append(" · ");
                }
                if (s.tideSec >= 0) {
                    sb.append("退潮").append(formatClock(s.tideSec)).append(" · ");
                }
                if (s.statusHint != null && !s.statusHint.isEmpty()) {
                    sb.append(s.statusHint);
                } else {
                    sb.append("识图中…");
                }
                liveStatusText.setText(sb.toString());
                liveStatusText.setTextColor(lastPlanExtracting ? p.gold : p.text);
            }
            if (extractBtn != null) {
                extractBtn.setText(s.forceExtract ? "取消撤" : "撤离");
                extractBtn.setTextColor(s.forceExtract ? p.gold : p.accent);
            }
        }
        updateVisibilityAndChrome();
        map.onTrackingUpdated(s);
    }

    private static String formatClock(int totalSec) {
        int sec = Math.max(0, totalSec);
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    void reload() {
        int opVal = Math.max(MIN_OPACITY, Math.min(MAX_OPACITY, prefs.getInt("opacity", DEFAULT_OPACITY)));
        updatingSlider = true;
        opacitySlider.setProgress(opVal - MIN_OPACITY);
        opacityLabel.setText("透明 " + opVal + "%");
        updatingSlider = false;

        // Opacity is controlled at the WindowManager.LayoutParams.alpha level so lock/unlock never shifts alpha.
        setAlpha(1f);
        updateVisibilityAndChrome();
        map.reload();
        refreshRouteButton();
        refreshWireButton();
        syncZoomUi(map.getZoomMultiplier());
    }
}
