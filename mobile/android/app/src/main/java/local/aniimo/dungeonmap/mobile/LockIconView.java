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
    private final RectF body = new RectF();
    private final boolean unlocked;
    private final float bodyW, bodyH, bodyR, strokeW, shackleR, shackleH, dotR;

    LockIconView(Context c, boolean unlocked) {
        super(c);
        this.unlocked = unlocked;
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

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
