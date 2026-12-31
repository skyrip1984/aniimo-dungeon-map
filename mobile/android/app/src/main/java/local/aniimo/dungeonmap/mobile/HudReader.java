package local.aniimo.dungeonmap.mobile;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java lightweight digit OCR for the fixed left-HUD strips:
 * - Match timer: `MM:SS`
 * - Tide countdown: `M:SS`
 * - Coin extraction progress: `[X/300000]`
 */
final class HudReader {
    static final int GW = 8;
    static final int GH = 12;

    static final class Reading {
        final int remainSec; // -1 if unreadable
        final int tideSec;   // -1 if unreadable
        final int coins;     // -1 if unreadable
        final int coinGoal;  // -1 if unreadable (caller defaults to 300000)

        Reading(int remainSec, int tideSec, int coins, int coinGoal) {
            this.remainSec = remainSec;
            this.tideSec = tideSec;
            this.coins = coins;
            this.coinGoal = coinGoal;
        }
    }

    private static final class GlyphTemplate {
        final char ch;
        final float[] norm;

        GlyphTemplate(char ch, String[] rows) {
            this.ch = ch;
            this.norm = new float[GW * GH];
            for (int y = 0; y < GH; y++) {
                String row = rows[y];
                for (int x = 0; x < GW; x++) {
                    this.norm[y * GW + x] = row.charAt(x) == '#' ? 1f : 0f;
                }
            }
        }
    }

    // Clean 8x12 sans-serif binary templates matching the game's white UI numerals.
    private static final GlyphTemplate[] TEMPLATES = {
        new GlyphTemplate('0', new String[]{
            "..####..", ".######.", "##...###", "##....##", "##....##", "##....##",
            "##....##", "##....##", "##....##", "###...##", ".######.", "..####.."
        }),
        new GlyphTemplate('1', new String[]{
            "...###..", "..####..", ".#####..", "...###..", "...###..", "...###..",
            "...###..", "...###..", "...###..", "...###..", ".#######", ".#######"
        }),
        new GlyphTemplate('1', new String[]{
            "######..", "######..", ".....##.", ".....##.", ".....##.", ".....##.",
            ".....##.", ".....##.", ".....##.", ".....##.", ".....##.", ".....##."
        }),
        new GlyphTemplate('2', new String[]{
            ".#####..", "#######.", "##...###", ".....###", ".....##.", "....###.",
            "...###..", "..###...", ".###....", "###.....", "########", "########"
        }),
        new GlyphTemplate('3', new String[]{
            ".#####..", "#######.", "##...###", ".....###", "...####.", "..####..",
            ".....###", "......##", "......##", "##...###", "#######.", ".#####.."
        }),
        new GlyphTemplate('4', new String[]{
            "....###.", "...####.", "...####.", "..##.##.", ".##..##.", "##...##.",
            "########", "########", ".....##.", ".....##.", ".....##.", ".....##."
        }),
        new GlyphTemplate('5', new String[]{
            ".######.", ".######.", "##......", "##......", "######..", "#######.",
            ".....###", "......##", "......##", "##...###", "#######.", ".#####.."
        }),
        new GlyphTemplate('6', new String[]{
            "..#####.", ".######.", "###.....", "##......", "######..", "#######.",
            "##...###", "##....##", "##....##", "###..###", ".######.", "..####.."
        }),
        new GlyphTemplate('7', new String[]{
            "########", "########", ".....###", "....###.", "....##..", "...###..",
            "...##...", "..###...", "..##....", "..##....", ".###....", ".##....."
        }),
        new GlyphTemplate('8', new String[]{
            "..####..", ".######.", "##...###", "##...###", ".######.", ".######.",
            "##...###", "##....##", "##....##", "###..###", ".######.", "..####.."
        }),
        new GlyphTemplate('9', new String[]{
            "..####..", ".######.", "###..###", "##....##", "##....##", ".#######",
            "..######", "......##", ".....###", "....###.", ".#####..", ".####..."
        }),
        new GlyphTemplate(':', new String[]{
            "........", "........", "...##...", "...##...", "........", "........",
            "........", "........", "...##...", "...##...", "........", "........"
        }),
        new GlyphTemplate('/', new String[]{
            "......##", ".....###", ".....##.", "....###.", "....##..", "...###..",
            "...##...", "..###...", "..##....", ".###....", ".##.....", "##......"
        }),
    };

    Reading read(int[] argb, int w, int h, float minimapCx, float minimapCy) {
        if (argb == null || w <= h || h < 180) {
            return new Reading(-1, -1, -1, -1);
        }
        float xL = minimapCx - 0.104f * h;

        String timerStr = readStrip(argb, w, h,
                Math.round(xL + 0.019f * h), Math.round(0.482f * h),
                Math.round(xL + 0.120f * h), Math.round(0.522f * h));
        int remainSec = parseClock(timerStr, 900);

        String tideStr = readStrip(argb, w, h,
                Math.round(minimapCx + 0.125f * h), Math.round(0.224f * h),
                Math.round(minimapCx + 0.215f * h), Math.round(0.272f * h));
        int tideSec = parseClock(tideStr, 600);

        String coinsStr = readStrip(argb, w, h,
                Math.round(xL + 0.18f * h), Math.round(0.385f * h),
                Math.round(xL + 0.68f * h), Math.round(0.432f * h));
        int[] coinsPair = parseCoins(coinsStr);

        return new Reading(remainSec, tideSec, coinsPair[0], coinsPair[1]);
    }

    static String readStrip(int[] argb, int w, int h, int x0, int y0, int x1, int y1) {
        x0 = Math.max(0, x0);
        y0 = Math.max(0, y0);
        x1 = Math.min(w, x1);
        y1 = Math.min(h, y1);
        int sw = x1 - x0;
        int sh = y1 - y0;
        if (sw < 8 || sh < 8) return "";

        boolean[] white = new boolean[sw * sh];
        int[] colCount = new int[sw];
        for (int y = 0; y < sh; y++) {
            int srcRow = (y0 + y) * w + x0;
            int dstRow = y * sw;
            for (int x = 0; x < sw; x++) {
                int px = argb[srcRow + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                int max = Math.max(r, Math.max(g, b));
                int min = Math.min(r, Math.min(g, b));
                if (r > 195 && g > 195 && b > 195 && (max - min) < 45) {
                    white[dstRow + x] = true;
                    colCount[x]++;
                }
            }
        }

        List<int[]> runs = new ArrayList<>();
        int x = 0;
        while (x < sw) {
            while (x < sw && colCount[x] == 0) x++;
            if (x >= sw) break;
            int start = x;
            while (x < sw && colCount[x] > 0) x++;
            int end = x;
            runs.add(new int[]{start, end});
        }
        if (runs.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        float[] glyph = new float[GW * GH];
        for (int[] run : runs) {
            int rx0 = run[0];
            int rx1 = run[1];
            int rw = rx1 - rx0;
            int ry0 = sh;
            int ry1 = -1;
            int fgCount = 0;
            for (int yy = 0; yy < sh; yy++) {
                int row = yy * sw;
                for (int xx = rx0; xx < rx1; xx++) {
                    if (white[row + xx]) {
                        if (yy < ry0) ry0 = yy;
                        if (yy > ry1) ry1 = yy;
                        fgCount++;
                    }
                }
            }
            if (ry1 < ry0 || fgCount < 3) continue;
            int rh = ry1 - ry0 + 1;
            // Ignore thin bracket edges or huge icon blobs
            if (rw > sh * 1.4f || rh < Math.max(3, sh / 5)) continue;
            // Fast path: narrow vertical column pair with vertical gap is ':'
            float aspect = rw / (float) Math.max(1, rh);
            if (aspect < 0.30f) {
                int midEmpty = 0;
                int midStart = ry0 + rh / 3;
                int midEnd = ry0 + (rh * 2) / 3;
                for (int yy = midStart; yy < midEnd; yy++) {
                    boolean any = false;
                    for (int xx = rx0; xx < rx1; xx++) {
                        if (white[yy * sw + xx]) {
                            any = true;
                            break;
                        }
                    }
                    if (!any) midEmpty++;
                }
                if (midEmpty >= Math.max(1, (midEnd - midStart) / 2)) {
                    sb.append(':');
                    continue;
                }
            }

            // Resample glyph bbox to 8x12 binary/float grid.
            for (int gy = 0; gy < GH; gy++) {
                int sy = Math.min(ry1, ry0 + (gy * rh) / GH);
                int row = sy * sw;
                for (int gx = 0; gx < GW; gx++) {
                    int sx = Math.min(rx1 - 1, rx0 + (gx * rw) / GW);
                    glyph[gy * GW + gx] = white[row + sx] ? 1f : 0f;
                }
            }
            char bestChar = matchGlyph(glyph, aspect);
            if (bestChar != 0) sb.append(bestChar);
        }
        return sb.toString();
    }

    private static char matchGlyph(float[] glyph, float aspect) {
        char best = 0;
        float bestScore = 0.38f;
        for (GlyphTemplate t : TEMPLATES) {
            if (t.ch == ':' && aspect > 0.45f) continue;
            if (t.ch == '1' && aspect > 0.78f) continue;
            if (t.ch != '1' && t.ch != ':' && aspect < 0.36f) continue;
            float inter = 0f;
            float union = 0f;
            for (int i = 0; i < GW * GH; i++) {
                float a = glyph[i];
                float b = t.norm[i];
                if (a > 0.5f && b > 0.5f) inter += 1f;
                if (a > 0.5f || b > 0.5f) union += 1f;
            }
            float iou = union > 0f ? inter / union : 0f;
            if (iou > bestScore) {
                bestScore = iou;
                best = t.ch;
            }
        }
        return best;
    }

    static int parseClock(String text, int maxSec) {
        if (text == null || text.isEmpty()) return -1;
        // Keep only digits and ':'
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= '0' && c <= '9') || c == ':') clean.append(c);
        }
        String s = clean.toString();
        int colon = s.indexOf(':');
        if (colon <= 0 || colon >= s.length() - 2) return -1;
        String minStr = s.substring(Math.max(0, colon - 2), colon);
        String secStr = s.substring(colon + 1, Math.min(s.length(), colon + 3));
        if (secStr.length() != 2) return -1;
        try {
            int mm = Integer.parseInt(minStr);
            int ss = Integer.parseInt(secStr);
            if (ss < 0 || ss >= 60) return -1;
            int total = mm * 60 + ss;
            return (total > 0 && total <= maxSec) ? total : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static int[] parseCoins(String text) {
        if (text == null || text.isEmpty()) return new int[]{-1, -1};
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= '0' && c <= '9') || c == '/') clean.append(c);
        }
        String s = clean.toString();
        int slash = s.indexOf('/');
        if (slash <= 0 || slash >= s.length() - 1) return new int[]{-1, -1};
        String left = s.substring(0, slash);
        String right = s.substring(slash + 1);
        try {
            int coins = Integer.parseInt(left);
            int goal = Integer.parseInt(right);
            if (coins < 0 || coins > 999999 || goal < 10000 || goal > 9999999) {
                return new int[]{-1, -1};
            }
            return new int[]{coins, goal};
        } catch (NumberFormatException ignored) {
            return new int[]{-1, -1};
        }
    }
}
