package local.aniimo.dungeonmap.mobile;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** Minimal padlock icon (closed = lock button, open = unlock button). Zero allocations in onDraw. */
final class LockIconView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shackle = new Path();
    private final Path keyholeSlot = new Path();
    private final RectF body = new RectF();
    private final boolean unlocked;
    private final boolean gameHudStyle;
    private final float bodyW, bodyH, bodyR, strokeW, shackleR, shackleH, dotR;

    LockIconView(Context c, boolean unlocked) {
        this(c, unlocked, false);
    }

    LockIconView(Context c, boolean unlocked, boolean gameHudStyle) {
        super(c);
        this.unlocked = unlocked;
        this.gameHudStyle = gameHudStyle;
        bodyW = Ui.dp(c, 9.6f);
        bodyH = Ui.dp(c, 7.0f);
        bodyR = Ui.dp(c, 1.8f);
        strokeW = Ui.dp(c, 1.45f);
        shackleR = Ui.dp(c, 2.9f);
        shackleH = Ui.dp(c, 2.4f);
        dotR = Ui.dp(c, 1.0f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        setClickable(true);
        setFocusable(true);
        setContentDescription(unlocked ? "解除地图穿透锁定" : "锁定穿透模式");
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;

        if (gameHudStyle) {
            drawGameHudOpenLock(c, cx, cy);
            return;
        }

        float bx = unlocked ? cx - shackleR * 0.65f : cx;

        // Slightly shift vertically so shackle + body look visually centered
        float bodyTop = cy - bodyH * 0.25f;
        float bodyBottom = bodyTop + bodyH;
        body.set(bx - bodyW / 2f, bodyTop, bx + bodyW / 2f, bodyBottom);

        // Shackle
        shackle.reset();
        if (!unlocked) {
            float sxLeft = bx - shackleR;
            float sxRight = bx + shackleR;
            float archBottom = bodyTop - shackleH;
            shackle.moveTo(sxLeft, bodyTop);
            shackle.lineTo(sxLeft, archBottom);
            shackle.cubicTo(sxLeft, archBottom - shackleR * 1.15f,
                sxRight, archBottom - shackleR * 1.15f,
                sxRight, archBottom);
            shackle.lineTo(sxRight, bodyTop);
        } else {
            // Open padlock: arch lifted and hinged on the right side
            float hingeX = bx + shackleR;
            float archLeft = hingeX;
            float archRight = hingeX + shackleR * 2f;
            float archBottom = bodyTop - shackleH * 1.15f;
            shackle.moveTo(archLeft, bodyTop);
            shackle.lineTo(archLeft, archBottom);
            shackle.cubicTo(archLeft, archBottom - shackleR * 1.15f,
                archRight, archBottom - shackleR * 1.15f,
                archRight, archBottom);
            shackle.lineTo(archRight, archBottom + shackleH * 0.55f);
        }

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(strokeW);
        paint.setColor(Ui.palette(getContext()).accent);
        c.drawPath(shackle, paint);

        // Padlock body
        c.drawRoundRect(body, bodyR, bodyR, paint);

        // Keyhole dot
        paint.setStyle(Paint.Style.FILL);
        c.drawCircle(bx, bodyTop + bodyH * 0.5f, dotR, paint);
    }

    /** Game-native solid-white open-padlock silhouette with cutout keyhole & soft dark halo. */
    private void drawGameHudOpenLock(Canvas c, float cx, float cy) {
        float unit = Math.min(getWidth(), getHeight()) / 24f;
        if (unit <= 0f) return;

        float bx = cx - 2.0f * unit;
        float bw = 13.5f * unit;
        float bh = 10.6f * unit;
        float br = 2.6f * unit;
        float bodyTop = cy - 0.6f * unit;
        float bodyBottom = bodyTop + bh;

        float sr = 3.8f * unit;
        float hingeX = bx + sr * 0.85f;
        float archLeft = hingeX;
        float archRight = hingeX + sr * 2.0f;
        float archBottom = bodyTop - 3.6f * unit;

        shackle.reset();
        shackle.moveTo(archLeft, bodyTop + 0.6f * unit);
        shackle.lineTo(archLeft, archBottom);
        shackle.cubicTo(
            archLeft, archBottom - sr * 1.35f,
            archRight, archBottom - sr * 1.35f,
            archRight, archBottom
        );
        shackle.lineTo(archRight, archBottom + 2.2f * unit);

        float shackleStroke = 2.6f * unit;
        float haloStroke = 4.2f * unit;
        float shadowDy = 1.0f * unit;

        // Soft drop shadow pass for crispness on bright scenes (snow/water/sand).
        body.set(bx - bw / 2f, bodyTop + shadowDy, bx + bw / 2f, bodyBottom + shadowDy);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x5a000000);
        c.drawRoundRect(body, br, br, paint);

        c.save();
        c.translate(0f, shadowDy);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(shackleStroke);
        paint.setColor(0x5a000000);
        c.drawPath(shackle, paint);
        c.restore();

        // Subtle dark outer halo around shackle and body.
        body.set(bx - bw / 2f, bodyTop, bx + bw / 2f, bodyBottom);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(haloStroke);
        paint.setColor(0x40000000);
        c.drawPath(shackle, paint);
        paint.setStrokeWidth(1.6f * unit);
        c.drawRoundRect(body, br, br, paint);

        // Crisp white open shackle + solid white padlock body.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(shackleStroke);
        paint.setColor(0xf5ffffff);
        c.drawPath(shackle, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xf5ffffff);
        c.drawRoundRect(body, br, br, paint);

        // Dark keyhole cutout matching the game's solid-white-with-cutout icon language.
        float khY = bodyTop + bh * 0.43f;
        float khR = 1.65f * unit;
        keyholeSlot.reset();
        keyholeSlot.moveTo(bx - 0.9f * unit, khY + 0.6f * unit);
        keyholeSlot.lineTo(bx + 0.9f * unit, khY + 0.6f * unit);
        keyholeSlot.lineTo(bx + 1.2f * unit, khY + 3.4f * unit);
        keyholeSlot.lineTo(bx - 1.2f * unit, khY + 3.4f * unit);
        keyholeSlot.close();
        paint.setColor(0xc81a2028);
        c.drawCircle(bx, khY, khR, paint);
        c.drawPath(keyholeSlot, paint);
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
