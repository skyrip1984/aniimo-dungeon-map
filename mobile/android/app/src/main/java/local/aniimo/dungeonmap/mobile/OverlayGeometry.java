package local.aniimo.dungeonmap.mobile;

/** Coordinates are physical display pixels; safe bounds exclude bars and cutouts. */
final class OverlayGeometry {
    static final class Box {
        final int x, y, width, height;

        Box(int x, int y, int width, int height) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(Math.max(min, max), value));
    }

    private static float clamp01(float value) {
        return Float.isFinite(value) ? Math.max(0f, Math.min(1f, value)) : 0f;
    }

    static Box bubble(Box safe, int size, int x, int y) {
        return new Box(clamp(x, safe.x, safe.x + safe.width - size), clamp(y, safe.y, safe.y + safe.height - size), size, size);
    }

    static boolean left(Box safe, Box bubble) {
        return bubble.x + bubble.width / 2 <= safe.x + safe.width / 2;
    }

    static Box panel(Box safe, Box bubble, int width, int height) {
        int w = Math.min(width, safe.width), h = Math.min(height, safe.height);
        int x = left(safe, bubble) ? bubble.x : bubble.x + bubble.width - w;
        int y = bubble.y + bubble.height / 2 - h / 2;
        return new Box(clamp(x, safe.x, safe.x + safe.width - w), clamp(y, safe.y, safe.y + safe.height - h), w, h);
    }

    static Box centered(Box safe, int width, int height) {
        int w = Math.min(Math.max(1, width), safe.width);
        int h = Math.min(Math.max(1, height), safe.height);
        return new Box(safe.x + (safe.width - w) / 2, safe.y + (safe.height - h) / 2, w, h);
    }

    static Box clampBox(Box safe, int x, int y, int width, int height, int minW, int minH) {
        int w = clamp(width, Math.min(minW, safe.width), safe.width);
        int h = clamp(height, Math.min(minH, safe.height), safe.height);
        int cx = clamp(x, safe.x, safe.x + safe.width - w);
        int cy = clamp(y, safe.y, safe.y + safe.height - h);
        return new Box(cx, cy, w, h);
    }

    static Box restorePanel(Box safe, float nx, float ny, float nw, float nh,
                            int defaultW, int defaultH, int minW, int minH) {
        if (!Float.isFinite(nx) || !Float.isFinite(ny) || !Float.isFinite(nw) || !Float.isFinite(nh)
            || nw <= 0f || nh <= 0f) {
            return centered(safe, Math.max(minW, defaultW), Math.max(minH, defaultH));
        }
        int w = clamp(Math.round(nw * safe.width), Math.min(minW, safe.width), safe.width);
        int h = clamp(Math.round(nh * safe.height), Math.min(minH, safe.height), safe.height);
        int x = safe.x + Math.round(clamp01(nx) * Math.max(0, safe.width - w));
        int y = safe.y + Math.round(clamp01(ny) * Math.max(0, safe.height - h));
        return clampBox(safe, x, y, w, h, minW, minH);
    }

    static Box restore(Box safe, int size, float x, float y) {
        float nx = Float.isFinite(x) ? Math.max(0, Math.min(1, x)) : 0;
        float ny = Float.isFinite(y) ? Math.max(0, Math.min(1, y)) : .28f;
        return bubble(safe, size, safe.x + Math.round(nx * Math.max(0, safe.width - size)),
            safe.y + Math.round(ny * Math.max(0, safe.height - size)));
    }
}
