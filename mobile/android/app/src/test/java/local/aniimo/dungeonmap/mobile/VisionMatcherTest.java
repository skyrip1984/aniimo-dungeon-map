package local.aniimo.dungeonmap.mobile;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public final class VisionMatcherTest {
    private static byte[] buildSyntheticGrid(int cx, int cy) {
        byte[] lum = new byte[512 * 512];
        // Cross-shaped bright room + corridor pattern
        for (int y = cy - 28; y <= cy + 28; y++) {
            for (int x = cx - 28; x <= cx + 28; x++) {
                if (x >= 0 && x < 512 && y >= 0 && y < 512) {
                    boolean horiz = Math.abs(y - cy) <= 7;
                    boolean vert = Math.abs(x - cx) <= 7;
                    boolean box = Math.abs(x - cx) <= 14 && Math.abs(y - cy) <= 14;
                    if (horiz || vert || box) {
                        lum[y * 512 + x] = (byte) 190;
                    } else {
                        lum[y * 512 + x] = (byte) 20;
                    }
                }
            }
        }
        return lum;
    }

    @Test
    public void rejectsOuterIslandOrHighVarianceFrame() {
        VisionMatcher.MapGrid g = new VisionMatcher.MapGrid(
                20080, buildSyntheticGrid(256, 360), 1024, 1440, 1024, 400, new float[]{0, 0, 2048, 2048});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(g));

        int w = 792, h = 360;
        int[] noisy = new int[w * h];
        for (int i = 0; i < noisy.length; i++) {
            int v = (i % 2 == 0) ? 20 : 230;
            noisy[i] = 0xff000000 | (v << 16) | (v << 8) | v;
        }
        assertNull(matcher.matchBigMap(noisy, w, h));
    }

    @Test
    public void tracksMinimapPositionOnSyntheticGrid() {
        int entGx = 256, entGy = 320;
        byte[] grid = buildSyntheticGrid(entGx, entGy);
        VisionMatcher.MapGrid mg = new VisionMatcher.MapGrid(
                20080, grid, entGx * 4f, entGy * 4f, 1024f, 500f, new float[]{0, 0, 2048, 2048});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(mg));

        // Build synthetic 1584x720 gameplay frame with minimap centered at (196, 113)
        int w = 1584, h = 720;
        int[] argb = new int[w * h];
        for (int i = 0; i < argb.length; i++) {
            argb[i] = ((i & 1) == 0) ? 0xff101820 : 0xffd0d8e0; // high std gameplay frame
        }
        float cx = 196f, cy = 113f;
        float scMini = h / 1477.0f;
        float invScale = 1.0f / (scMini * 4.0f);
        // True player offset from entrance: +12 map px X, -8 map px Y
        float trueGx = entGx + 3f;
        float trueGy = entGy - 2f;
        int rMax = Math.round(0.095f * h);
        for (int dy = -rMax; dy <= rMax; dy++) {
            for (int dx = -rMax; dx <= rMax; dx++) {
                if (dx * dx + dy * dy > rMax * rMax) continue;
                int sx = Math.round(cx + dx);
                int sy = Math.round(cy + dy);
                int gx = Math.max(0, Math.min(511, Math.round(trueGx + dx * invScale)));
                int gy = Math.max(0, Math.min(511, Math.round(trueGy + dy * invScale)));
                int lum = grid[gy * 512 + gx] & 0xff;
                argb[sy * w + sx] = 0xff000000 | (lum << 16) | (lum << 8) | lum;
            }
        }

        VisionMatcher.TrackResult tr = matcher.trackMinimap(
                20080, argb, w, h, cx, cy, entGx * 4f, entGy * 4f, false);
        assertNotNull(tr);
        assertTrue("Expected high NCC, got " + tr.ncc, tr.ncc > 0.80f);
        assertEquals(trueGx * 4f, tr.mapX, 8f);
        assertEquals(trueGy * 4f, tr.mapY, 8f);
    }

    @Test
    public void matchesBigMapWithPortalVector() {
        int entGx = 256, entGy = 340;
        int extGx = 256, extGy = 170;
        byte[] g1 = buildSyntheticGrid(entGx, entGy);
        byte[] g2 = buildSyntheticGrid(200, 200);
        VisionMatcher.MapGrid m1 = new VisionMatcher.MapGrid(
                20080, g1, entGx * 4f, entGy * 4f, extGx * 4f, extGy * 4f, new float[]{0, 0, 2048, 2048});
        VisionMatcher.MapGrid m2 = new VisionMatcher.MapGrid(
                20075, g2, 800f, 800f, 1600f, 800f, new float[]{0, 0, 2048, 2048});
        VisionMatcher matcher = new VisionMatcher(Arrays.asList(m1, m2));

        int w = 792, h = 360;
        int[] argb = new int[w * h];
        // Blue-grey dungeon fog background
        Arrays.fill(argb, 0xff46546a);

        float scale4 = h / 1368.0f;
        float entSx = 396f, entSy = 220f;
        float extSx = entSx + (m1.exitX - m1.entranceX) * scale4;
        float extSy = entSy + (m1.exitY - m1.entranceY) * scale4;

        // Render explored entrance room luminance around (entSx, entSy)
        for (int dy = -32; dy <= 32; dy++) {
            for (int dx = -32; dx <= 32; dx++) {
                if (dx * dx + dy * dy > 32 * 32) continue;
                int gx = Math.max(0, Math.min(511, Math.round(entGx + dx / (scale4 * 4f))));
                int gy = Math.max(0, Math.min(511, Math.round(entGy + dy / (scale4 * 4f))));
                int lum = g1[gy * 512 + gx] & 0xff;
                int sx = Math.round(entSx + dx);
                int sy = Math.round(entSy + dy);
                if (sx >= 0 && sx < w && sy >= 0 && sy < h) {
                    argb[sy * w + sx] = 0xff000000 | (lum << 16) | (lum << 8) | lum;
                }
            }
        }
        // Paint golden entrance cluster & blue exit cluster
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                argb[Math.round(entSy + dy) * w + Math.round(entSx + dx)] = 0xffe09840;
                argb[Math.round(extSy + dy) * w + Math.round(extSx + dx)] = 0xff50a8f8;
            }
        }

        VisionMatcher.BigMapResult res = matcher.matchBigMap(argb, w, h);
        assertNotNull(res);
        assertEquals(20080, res.mapId);
        assertTrue(res.matchedExit);
    }
}
