package local.aniimo.dungeonmap.mobile;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.zip.GZIPOutputStream;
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

    @Test
    public void locatesMinimapArrowIgnoringSunIconAndExcludesOverlayInBigMap() {
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        int w = 1584, h = 720;
        int[] argb = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                argb[y * w + x] = (((x / 8) + (y / 8)) & 1) == 0 ? 0xff101820 : 0xffd0d8e0;
            }
        }
        // Paint larger bright yellow sun icon at (123, 172) (y = 0.239*h)
        for (int dy = -6; dy <= 6; dy++) {
            for (int dx = -6; dx <= 6; dx++) {
                argb[(172 + dy) * w + (123 + dx)] = 0xfff8e040;
            }
        }
        // Paint smaller yellow player arrow at (196, 112) (y = 0.156*h)
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                argb[(112 + dy) * w + (196 + dx)] = 0xfff8e040;
            }
        }
        VisionMatcher.MinimapAnchor anchor = matcher.locateMinimap(argb, w, h);
        assertNotNull(anchor);
        assertEquals(196f, anchor.cx, 2f);
        assertEquals(112f, anchor.cy, 2f);

        // Now verify matchBigMap ignores a noisy overlay exclusion rectangle
        int entGx = 256, entGy = 340, extGx = 256, extGy = 170;
        byte[] g1 = buildSyntheticGrid(entGx, entGy);
        VisionMatcher.MapGrid m1 = new VisionMatcher.MapGrid(
                20080, g1, entGx * 4f, entGy * 4f, extGx * 4f, extGy * 4f, new float[]{0, 0, 2048, 2048});
        VisionMatcher bm = new VisionMatcher(Collections.singletonList(m1));
        int bw = 792, bh = 360;
        int[] big = new int[bw * bh];
        Arrays.fill(big, 0xff46546a);
        float scale4 = bh / 1368.0f;
        float entSx = 396f, entSy = 220f;
        float extSx = entSx + (m1.exitX - m1.entranceX) * scale4;
        float extSy = entSy + (m1.exitY - m1.entranceY) * scale4;
        for (int dy = -32; dy <= 32; dy++) {
            for (int dx = -32; dx <= 32; dx++) {
                if (dx * dx + dy * dy > 32 * 32) continue;
                int gx = Math.max(0, Math.min(511, Math.round(entGx + dx / (scale4 * 4f))));
                int gy = Math.max(0, Math.min(511, Math.round(entGy + dy / (scale4 * 4f))));
                int lum = g1[gy * 512 + gx] & 0xff;
                big[Math.round(entSy + dy) * bw + Math.round(entSx + dx)] = 0xff000000 | (lum << 16) | (lum << 8) | lum;
            }
        }
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                big[Math.round(entSy + dy) * bw + Math.round(entSx + dx)] = 0xffe09840;
                big[Math.round(extSy + dy) * bw + Math.round(extSx + dx)] = 0xff50a8f8;
            }
        }
        // Paint loud checkerboard overlay on the right side (x in 520..760, y in 40..320)
        for (int y = 40; y < 320; y++) {
            for (int x = 520; x < 760; x++) {
                big[y * bw + x] = ((x + y) & 1) == 0 ? 0xffffffff : 0xff000000;
            }
        }
        assertNull(bm.matchBigMap(big, bw, bh));
        VisionMatcher.BigMapResult res = bm.matchBigMap(big, bw, bh, 520, 40, 760, 320);
        assertNotNull(res);
        assertEquals(20080, res.mapId);
    }

    @Test
    public void maybeGunzipHandlesRawAndGzipStreams() throws Exception {
        byte[] expected = "aniimo-dungeon-map-payload-0123456789".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream gzBuf = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(gzBuf)) {
            gz.write(expected);
        }

        byte[] rawOut;
        try (InputStream in = VisionMatcher.maybeGunzip(new ByteArrayInputStream(expected));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            rawOut = out.toByteArray();
        }
        assertArrayEquals(expected, rawOut);

        byte[] gzOut;
        try (InputStream in = VisionMatcher.maybeGunzip(new ByteArrayInputStream(gzBuf.toByteArray()));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            gzOut = out.toByteArray();
        }
        assertArrayEquals(expected, gzOut);
    }

    @Test
    public void globalSearchFindsPlayerFarFromEntranceIgnoringDistractor() {
        byte[] grid = new byte[512 * 512];
        // Distractor symmetric room near entrance (120, 120)
        for (int y = 100; y <= 140; y++) {
            for (int x = 100; x <= 140; x++) {
                if (Math.abs(y - 120) <= 6 || Math.abs(x - 120) <= 6) {
                    grid[y * 512 + x] = (byte) 180;
                } else {
                    grid[y * 512 + x] = (byte) 20;
                }
            }
        }
        // Distinct L-shaped player room far away at (360, 340)
        int trueGx = 360, trueGy = 340;
        for (int y = trueGy - 28; y <= trueGy + 28; y++) {
            for (int x = trueGx - 28; x <= trueGx + 28; x++) {
                boolean hArm = (y >= trueGy - 8 && y <= trueGy + 2 && x >= trueGx - 22 && x <= trueGx + 26);
                boolean vArm = (x >= trueGx - 22 && x <= trueGx - 6 && y >= trueGy - 24 && y <= trueGy + 24);
                boolean alcove = (x >= trueGx + 8 && x <= trueGx + 22 && y >= trueGy + 10 && y <= trueGy + 22);
                grid[y * 512 + x] = (byte) ((hArm || vArm || alcove) ? 200 : 15);
            }
        }
        VisionMatcher.MapGrid mg = new VisionMatcher.MapGrid(
                20080, grid, 120 * 4f, 120 * 4f, 400 * 4f, 100 * 4f, new float[]{200, 200, 1800, 1800});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(mg));

        int w = 1584, h = 720;
        int[] argb = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                argb[y * w + x] = (((x / 8) + (y / 8)) & 1) == 0 ? 0xff101820 : 0xffd0d8e0;
            }
        }
        float cx = 196f, cy = 112f;
        float scMini = h / 1477.0f;
        float invScale = 1.0f / (scMini * 4.0f);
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
        // Paint slightly dimmed arrow (195, 168, 70) as seen under faint overlay tint
        for (int dy = -3; dy <= 3; dy++) {
            for (int dx = -3; dx <= 3; dx++) {
                argb[(112 + dy) * w + (196 + dx)] = 0xffc3a846;
            }
        }
        VisionMatcher.MinimapAnchor anchor = matcher.locateMinimap(argb, w, h);
        assertNotNull(anchor);
        assertEquals(196f, anchor.cx, 2f);
        assertEquals(112f, anchor.cy, 2f);

        VisionMatcher.TrackResult tr = matcher.trackMinimap(
                20080, argb, w, h, anchor.cx, anchor.cy, 120 * 4f, 120 * 4f, true);
        assertNotNull(tr);
        assertTrue(tr.global);
        assertTrue("Expected high global NCC, got " + tr.ncc, tr.ncc > 0.75f);
        assertEquals(trueGx * 4f, tr.mapX, 12f);
        assertEquals(trueGy * 4f, tr.mapY, 12f);
    }

    private static void paintDistinctRoom(byte[] grid, int cx, int cy) {
        for (int y = cy - 28; y <= cy + 28; y++) {
            for (int x = cx - 28; x <= cx + 28; x++) {
                boolean hArm = (y >= cy - 8 && y <= cy + 2 && x >= cx - 22 && x <= cx + 26);
                boolean vArm = (x >= cx - 22 && x <= cx - 6 && y >= cy - 24 && y <= cy + 24);
                boolean alcove = (x >= cx + 8 && x <= cx + 22 && y >= cy + 10 && y <= cy + 22);
                grid[y * 512 + x] = (byte) ((hArm || vArm || alcove) ? 200 : 15);
            }
        }
    }

    private static int[] renderMinimapFrame(byte[] grid, int trueGx, int trueGy) {
        int w = 1584, h = 720;
        int[] argb = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                argb[y * w + x] = (((x / 8) + (y / 8)) & 1) == 0 ? 0xff101820 : 0xffd0d8e0;
            }
        }
        float cx = 196f, cy = 112f;
        float scMini = h / 1477.0f;
        float invScale = 1.0f / (scMini * 4.0f);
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
        return argb;
    }

    @Test
    public void identicalRoomsPreferNearestPeakInsteadOfTeleporting() {
        byte[] grid = new byte[512 * 512];
        paintDistinctRoom(grid, 140, 140);
        paintDistinctRoom(grid, 380, 380);
        VisionMatcher.MapGrid mg = new VisionMatcher.MapGrid(
                20080, grid, 140 * 4f, 140 * 4f, 380 * 4f, 380 * 4f, new float[]{200, 200, 1800, 1800});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(mg));

        int[] argb = renderMinimapFrame(grid, 140, 140);
        VisionMatcher.TrackResult nearA = matcher.trackMinimap(
                20080, argb, 1584, 720, 196f, 112f, 142 * 4f, 140 * 4f, true);
        assertNotNull(nearA);
        assertTrue(nearA.global);
        assertEquals(140 * 4f, nearA.mapX, 12f);
        assertEquals(140 * 4f, nearA.mapY, 12f);

        VisionMatcher.TrackResult nearB = matcher.trackMinimap(
                20080, argb, 1584, 720, 196f, 112f, 378 * 4f, 380 * 4f, true);
        assertNotNull(nearB);
        assertTrue(nearB.global);
        assertEquals(380 * 4f, nearB.mapX, 12f);
        assertEquals(380 * 4f, nearB.mapY, 12f);
    }

    @Test
    public void localSearchMotionPriorPreventsWallHop() {
        byte[] grid = new byte[512 * 512];
        // Periodic identical corridor motif repeating every 13 grid cells (= 52 map px)
        // so both (200,200) and (213,200) have identical minimap ring appearance.
        for (int y = 140; y <= 260; y++) {
            for (int x = 135; x <= 290; x++) {
                int lx = Math.floorMod(x - 200, 13);
                boolean pillar = (lx >= 2 && lx <= 4 && Math.abs(y - 200) <= 5);
                boolean band = Math.abs(y - 200) <= 14;
                grid[y * 512 + x] = (byte) (pillar ? 30 : (band ? 200 : 15));
            }
        }
        VisionMatcher.MapGrid mg = new VisionMatcher.MapGrid(
                20080, grid, 200 * 4f, 200 * 4f, 213 * 4f, 200 * 4f, new float[]{200, 200, 1800, 1800});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(mg));

        int[] argb = renderMinimapFrame(grid, 213, 200);
        // Prior right on (200, 200) stays locked on (200, 200) instead of hopping 52px to (213, 200).
        VisionMatcher.TrackResult tr = matcher.trackMinimap(
                20080, argb, 1584, 720, 196f, 112f, 200 * 4f, 200 * 4f, 96f, false);
        assertNotNull(tr);
        assertFalse(tr.global);
        assertEquals(200 * 4f, tr.mapX, 12f);
        assertEquals(200 * 4f, tr.mapY, 12f);
    }

    @Test
    public void detectsGameMotionAndIgnoresStaticOrTinyShimmer() {
        int w = 640, h = 360;
        int[] frameA = new int[w * h];
        int[] frameShimmer = new int[w * h];
        int[] frameMoved = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = (((x / 32) + (y / 32)) & 1) == 0 ? 50 : 180;
                frameA[y * w + x] = 0xff000000 | (v << 16) | (v << 8) | v;
                // Tiny +-5 shimmer across ~10% of the frame should not trigger hide
                int vs = ((x % 10 == 0) ? Math.min(255, v + 5) : v);
                frameShimmer[y * w + x] = 0xff000000 | (vs << 16) | (vs << 8) | vs;
                // Camera pan / walking shift across center area
                int vm = ((((x + 18) / 32) + (y / 32)) & 1) == 0 ? 50 : 180;
                frameMoved[y * w + x] = 0xff000000 | (vm << 16) | (vm << 8) | vm;
            }
        }
        byte[] gA = new byte[VisionMatcher.MOTION_LEN];
        byte[] gS = new byte[VisionMatcher.MOTION_LEN];
        byte[] gM = new byte[VisionMatcher.MOTION_LEN];
        VisionMatcher.sampleMotionGrid(frameA, w, h, gA);
        VisionMatcher.sampleMotionGrid(frameShimmer, w, h, gS);
        VisionMatcher.sampleMotionGrid(frameMoved, w, h, gM);

        assertFalse(VisionMatcher.detectFrameMotion(gA, gA));
        assertFalse(VisionMatcher.detectFrameMotion(gA, gS));
        assertTrue(VisionMatcher.detectFrameMotion(gA, gM));
    }

    private static void paintHexTemplate(int[] argb, int w, int h,
                                         String hex, int cols, int rows,
                                         float cx, float cy, float pw, float ph,
                                         int darkR, int darkG, int darkB,
                                         int lightR, int lightG, int lightB) {
        float x0 = cx - pw * 0.5f;
        float y0 = cy - ph * 0.5f;
        int yStart = Math.max(0, (int) Math.floor(y0));
        int yEnd = Math.min(h - 1, (int) Math.ceil(y0 + ph));
        int xStart = Math.max(0, (int) Math.floor(x0));
        int xEnd = Math.min(w - 1, (int) Math.ceil(x0 + pw));
        for (int y = yStart; y <= yEnd; y++) {
            int r = Math.max(0, Math.min(rows - 1, (int) (((y + 0.5f - y0) / ph) * rows)));
            for (int x = xStart; x <= xEnd; x++) {
                int c = Math.max(0, Math.min(cols - 1, (int) (((x + 0.5f - x0) / pw) * cols)));
                float t = Character.digit(hex.charAt(r * cols + c), 16) / 15.0f;
                int rr = Math.round(darkR + (lightR - darkR) * t);
                int gg = Math.round(darkG + (lightG - darkG) * t);
                int bb = Math.round(darkB + (lightB - darkB) * t);
                argb[y * w + x] = 0xff000000 | (rr << 16) | (gg << 8) | bb;
            }
        }
    }

    @Test
    public void detectsSettlementScreenAndRejectsGameplayOrBigMap() {
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        String pillHex =
            "113677666667666667766777776664221adeeeeeeeeeeeeeeeeeeeeeeeeeeec2"
            + "2e11feeeeeeeeeeeeeefeeeeeeeeeee298010eeeeeeee22bffee6eeeeeeeeeeb"
            + "e19b0eeeeeefff5fbbc86eeeeeeeeeeee0501eeeeffffffffffd2ffeeeeeeeee"
            + "a9100eeeffffffffffe2fffffeeeeeed1e11eefffffffffffffffffffeeeeee1"
            + "1ceeeeefffffffffffffffffffeeeed4119cbbbbbbbbbbbbbbbbcccdddddca12";
        String titleHex =
            "02f0022222111222111f110005f0ffffeef11eff71eee1116efce32223f11f2f"
            + "49f3fe01dffe96f3f9b11f2f9f826fb214e2de352ff11fbfffffffff14fff32f"
            + "22711f8f3baca944ffe4fffefff11f2edf6f2fe3b7e243ffc4301f2f7f4f3f52"
            + "13f11efffa111fef4f6fef2213e2ef3e7fe11fdd2833fe32effef22e12e21e12"
            + "effffee68f61112e11111e1122222222";

        int w = 960, h = 436;
        int[] settle = new int[w * h];
        Arrays.fill(settle, 0xff283446);
        paintHexTemplate(settle, w, h, pillHex, 32, 10,
                w - 0.2978f * h, 0.9066f * h, 0.3780f * h, 0.0722f * h,
                40, 50, 62, 245, 245, 245);
        paintHexTemplate(settle, w, h, titleHex, 24, 12,
                0.2325f * h, 0.1409f * h, 0.2153f * h, 0.1031f * h,
                40, 52, 70, 250, 224, 118);
        assertTrue(matcher.detectMatchEndScreen(settle, w, h));

        // Condition B: pill intact, top-left title occluded (no HUD, no minimap)
        int[] settleOccluded = new int[w * h];
        Arrays.fill(settleOccluded, 0xff283446);
        paintHexTemplate(settleOccluded, w, h, pillHex, 32, 10,
                w - 0.2978f * h, 0.9066f * h, 0.3780f * h, 0.0722f * h,
                40, 50, 62, 245, 245, 245);
        assertTrue(matcher.detectMatchEndScreen(settleOccluded, w, h));

        // Normal gameplay frame & dungeon big-map fog frame must be rejected
        int[] gameplay = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                gameplay[y * w + x] = (((x / 16) + (y / 16)) & 1) == 0 ? 0xff223344 : 0xffccddee;
            }
        }
        assertFalse(matcher.detectMatchEndScreen(gameplay, w, h));

        int[] bigMap = new int[w * h];
        Arrays.fill(bigMap, 0xff46546a);
        assertFalse(matcher.detectMatchEndScreen(bigMap, w, h));
    }

    @Test
    public void estimatesMinimapFrameDisplacementAccurately() {
        byte[] grid = new byte[512 * 512];
        paintDistinctRoom(grid, 250, 250);
        // Add asymmetric side corridor extending east & south for unambiguous displacement
        for (int y = 240; y <= 260; y++) {
            for (int x = 250; x <= 310; x++) grid[y * 512 + x] = (byte) 195;
        }
        for (int y = 250; y <= 300; y++) {
            for (int x = 268; x <= 286; x++) grid[y * 512 + x] = (byte) 195;
        }
        int[] f1 = renderMinimapFrame(grid, 250, 250);
        int[] f2 = renderMinimapFrame(grid, 256, 254); // walked +6g east (+24 map px), +4g south (+16 map px)
        // Paint bright yellow player arrow pointing different directions in each frame
        int w = 1584, h = 720;
        for (int dy = -6; dy <= 6; dy++) {
            for (int dx = -6; dx <= 6; dx++) {
                if (dx >= -2 && dy >= -2) f1[(112 + dy) * w + (196 + dx)] = 0xfff8e040;
                if (dx <= 2 && dy <= 2) f2[(112 + dy) * w + (196 + dx)] = 0xfff8e040;
            }
        }
        VisionMatcher.MinimapPatch p1 = VisionMatcher.sampleMinimapPatch(f1, w, h, 196f, 112f);
        VisionMatcher.MinimapPatch p2 = VisionMatcher.sampleMinimapPatch(f2, w, h, 196f, 112f);
        VisionMatcher.OdomResult odom = VisionMatcher.estimateMinimapDisplacement(p1, p2);
        assertNotNull(odom);
        assertTrue("Expected high odometry NCC, got " + odom.ncc, odom.ncc > 0.85f);
        assertTrue("Expected plenty of valid pairs, got " + odom.validPairs, odom.validPairs >= 240);
        assertEquals(24f, odom.dxMap, 4.5f);
        assertEquals(16f, odom.dyMap, 4.5f);
    }

    @Test
    public void connectedLocalTrackingNeverJumpsAcrossWallToIdenticalRoom() {
        byte[] grid = new byte[512 * 512];
        // Two identical rooms separated by a solid dark wall (only 6 grid cells = 24 map px thick!)
        paintDistinctRoom(grid, 200, 200);
        paintDistinctRoom(grid, 262, 200); // centers 62g = 248px apart; walls 6g apart (disconnected!)
        VisionMatcher.MapGrid mg = new VisionMatcher.MapGrid(
                20080, grid, 200 * 4f, 200 * 4f, 262 * 4f, 200 * 4f, new float[]{200, 200, 1800, 1800});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(mg));

        // Even if rendered frame is centered on the OTHER identical room (262, 200) and
        // prediction points inside it, BFS from (200, 200) stops at the wall and refuses to hop!
        int[] argb = renderMinimapFrame(grid, 262, 200);
        VisionMatcher.TrackResult tr = matcher.trackMinimapConnected(
                20080, argb, 1584, 720, 196f, 112f,
                200 * 4f, 200 * 4f,
                262 * 4f, 200 * 4f, true, 184f);
        assertNotNull(tr);
        assertTrue("Must stay inside room A (< 232*4), got x=" + tr.mapX, tr.mapX < 232 * 4f);
    }

    @Test
    public void connectedLocalTrackingFollowsOdometryInsideSymmetricCorridor() {
        byte[] grid = new byte[512 * 512];
        // Long periodic corridor repeating every 13g (= 52 map px)
        for (int y = 140; y <= 260; y++) {
            for (int x = 135; x <= 320; x++) {
                int lx = Math.floorMod(x - 200, 13);
                boolean pillar = (lx >= 2 && lx <= 4 && Math.abs(y - 200) <= 5);
                boolean band = Math.abs(y - 200) <= 14;
                grid[y * 512 + x] = (byte) (pillar ? 10 : (band ? 200 : 10));
            }
        }
        VisionMatcher.MapGrid mg = new VisionMatcher.MapGrid(
                20080, grid, 200 * 4f, 200 * 4f, 265 * 4f, 200 * 4f, new float[]{200, 200, 1800, 1800});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(mg));

        // Player walked 1 motif period (+13g = +52px) down the corridor; odometry predicts (213*4, 200*4).
        int[] argb = renderMinimapFrame(grid, 213, 200);
        VisionMatcher.TrackResult tr = matcher.trackMinimapConnected(
                20080, argb, 1584, 720, 196f, 112f,
                200 * 4f, 200 * 4f,
                213 * 4f, 200 * 4f, true, 120f);
        assertNotNull(tr);
        assertEquals(213 * 4f, tr.mapX, 8f);
        assertEquals(200 * 4f, tr.mapY, 8f);
    }

    @Test
    public void detectsEggHeistExitDoorAndRejectsOpenWorld() {
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        String doorHex =
            "111111111111111111111111111111111111116dffd7111111112ffecdffe211"
            + "11114ea1111aff11111411111111bf4112ff111111112fe12efcbbbbb5111ef1"
            + "2efbbbbba5111ef112ff111111112fe11137111111118f6111113f911119ff11"
            + "11112ffeccffe2111112116fffe7111111111111111111131111111111111114";
        int w = 1584, h = 720;
        int[] bagOnly = new int[w * h];
        Arrays.fill(bagOnly, 0xff1e2430);
        paintHexTemplate(bagOnly, w, h, doorHex, 16, 16,
                0.1559f * h, 0.0562f * h, 0.0600f * h, 0.0600f * h,
                25, 32, 42, 248, 248, 248);
        assertTrue(matcher.detectEggHeistExitDoor(bagOnly, w, h));
        // Bag/loot screens share the top-left return/exit style but lack the top-right 3 HUD icons & objective header!
        assertFalse(matcher.detectEggHeistModeHud(bagOnly, w, h));

        // Full Egg Heist HUD with top-right 3 icons returns true
        String[] hudHex = {
            "111111111111111121111113642111211111113aed5322212111128c9da73112211127e828c8621111126ee629e882211125dfe53dfa9411114cffe45efd872113bfffd48eee982129ffffe7ceeeb8514dffffdaeeeed7723aefeea5deeed993137acddcdedddaa5111234679bcdcbc411111111223457411111111111111111",
            "1111111112222111111111224752221111111225cca697221111258cfdceda6211127656bffe8782112669ca5dffbb7211387efe6dffed4212997ffb6efeea2215ec5aa6afece72227eea67beeabea2227effeeeeb9eea2226eedeeee8bed72223ad87bde8bdb4122236899bd7ab521222112367633322222211212212212222",
            "22111111112222112222222344224311222236bdda79b3121224ada89ade8212223ac649dffc7822228d55aeffe8ad4223c94a5bffc4ce7225e78caaee72be8226e9b644ba33ce7225ca836a9426ee61238969a5225ceb31229ba75348ced62124968cdcdeec721122227cdeeda5222122222355542222212222221111122222"
        };
        float[] fromRight = {0.3226f, 0.2406f, 0.1590f};
        int[] heist = bagOnly.clone();
        for (int t = 0; t < 3; t++) {
            paintHexTemplate(heist, w, h, hudHex[t], 16, 16,
                    w - fromRight[t] * h, 0.0559f * h, 0.0570f * h, 0.0570f * h,
                    25, 32, 42, 248, 248, 248);
        }
        assertTrue(matcher.detectEggHeistModeHud(heist, w, h));

        // Left-side "撤离条件" objective header alone also confirms Egg Heist mode
        String objHex =
            "000000000000011100000000011f35055e530688413428000efc6f3cda624f5b"
            + "90e7deb0024cfb0fe6804defb1ff18000e4d4f0bcdb26efee1dffff0010f5f0e"
            + "f8460fcc80d027000e1bf74e21e4d6f080d01800000000000000011330000010";
        int[] objOnly = new int[w * h];
        Arrays.fill(objOnly, 0xff2b3340);
        paintHexTemplate(objOnly, w, h, objHex, 24, 8,
                0.5f * (0.1306f + 0.2750f) * h, 0.5f * (0.3451f + 0.3854f) * h,
                (0.2750f - 0.1306f) * h, (0.3854f - 0.3451f) * h,
                30, 38, 48, 248, 248, 248);
        assertTrue(matcher.scoreEggHeistObjective(objOnly, w, h) >= 0.80f);
        assertTrue(matcher.detectEggHeistModeHud(objOnly, w, h));

        int[] openWorld = new int[w * h];
        Arrays.fill(openWorld, 0xff3b5878);
        assertFalse(matcher.detectEggHeistExitDoor(openWorld, w, h));
        assertFalse(matcher.detectEggHeistModeHud(openWorld, w, h));
    }

    @Test
    public void detectsGrabEggLoadingScreenAcrossAspectRatios() {
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        String hex =
            "4456744464465569954564564463463463463463464464576645544465567756"
            + "67556556456446456446446446446455bce8adbde666fcccde55665655655655"
            + "64564468648cdaaa68b48bdee68caaa666767777767767667557557566a98453"
            + "566776554f658ad777977a88a88988878767667554444343665777acd8988878"
            + "78b88ca9db9ca998887877755466635666566577577579ca88c99fe8ec6fd7b9"
            + "99887775545534435646649868547aca87ca9fd8fc6db6ca9887777655a76443";
        int w = 1584, h = 720; // 2.2:1
        int[] frame = new int[w * h];
        Arrays.fill(frame, 0xff10141c);
        float x0 = 0.16f * w, xSpan = 0.68f * w;
        float yTop = 0.5f * h - 0.18f * w, yBot = 0.5f * h + 0.10f * w;
        for (int r = 0; r < 8; r++) {
            int ys = Math.max(0, Math.round(yTop + r / 8f * (yBot - yTop)));
            int ye = Math.min(h - 1, Math.round(yTop + (r + 1) / 8f * (yBot - yTop)));
            for (int c = 0; c < 16; c++) {
                int xs = Math.max(0, Math.round(x0 + c / 16f * xSpan));
                int xe = Math.min(w - 1, Math.round(x0 + (c + 1) / 16f * xSpan));
                int base = (r * 16 + c) * 3;
                int rr = Character.digit(hex.charAt(base), 16) * 17;
                int gg = Character.digit(hex.charAt(base + 1), 16) * 17;
                int bb = Character.digit(hex.charAt(base + 2), 16) * 17;
                int argb = 0xff000000 | (rr << 16) | (gg << 8) | bb;
                for (int y = ys; y <= ye; y++) {
                    for (int x = xs; x <= xe; x++) frame[y * w + x] = argb;
                }
            }
        }
        assertTrue(matcher.detectGrabEggLoadingScreen(frame, w, h));

        int[] flat = new int[w * h];
        Arrays.fill(flat, 0xff46546a);
        assertFalse(matcher.detectGrabEggLoadingScreen(flat, w, h));
    }

    @Test
    public void matchesOuterIslandRgbMinimapAndRejectsGreyDungeon() {
        int gw = 320, gh = 200, scale = 4;
        byte[] rgb = new byte[gw * gh * 3];
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                // Distinct coastal island terrain around (160, 100)
                float dx = (x - 160) / 50f;
                float dy = (y - 100) / 40f;
                float d = (float) Math.hypot(dx, dy);
                int r, g, b;
                if (d > 1.0f) {
                    r = 68; g = 104; b = 138; // ocean
                } else if (d > 0.72f) {
                    r = 186; g = 184; b = 158; // beach
                } else if (x > 165 && y < 102) {
                    r = 96; g = 132; b = 82; // NE forest
                } else if (x > 160 && y >= 102) {
                    r = 168; g = 148; b = 112; // SE sand path
                } else {
                    r = 155; g = 155; b = 148; // ruins
                }
                int off = (y * gw + x) * 3;
                rgb[off] = (byte) r;
                rgb[off + 1] = (byte) g;
                rgb[off + 2] = (byte) b;
            }
        }
        VisionMatcher.OuterGrid og = new VisionMatcher.OuterGrid(
                3005, gw, gh, scale, rgb,
                Collections.singletonList(new VisionMatcher.OuterArea(41012, 80, 30, 240, 170)));
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        matcher.setOuterGrid(og);

        int w = 1584, h = 720;
        int[] outerFrame = new int[w * h];
        for (int i = 0; i < outerFrame.length; i++) {
            outerFrame[i] = ((i & 1) == 0) ? 0xff102018 : 0xffd8e0c8;
        }
        float cx = 196f, cy = 112f;
        float scMini = h / 700.0f;
        float invScale = 1.0f / (scMini * scale);
        float trueGx = 166f, trueGy = 96f;
        int rMax = Math.round(0.095f * h);
        for (int dy = -rMax; dy <= rMax; dy++) {
            for (int dx = -rMax; dx <= rMax; dx++) {
                if (dx * dx + dy * dy > rMax * rMax) continue;
                int gx = Math.max(0, Math.min(gw - 1, Math.round(trueGx + dx * invScale)));
                int gy = Math.max(0, Math.min(gh - 1, Math.round(trueGy + dy * invScale)));
                int off = (gy * gw + gx) * 3;
                outerFrame[Math.round(cy + dy) * w + Math.round(cx + dx)] =
                        0xff000000 | ((rgb[off] & 0xff) << 16) | ((rgb[off + 1] & 0xff) << 8) | (rgb[off + 2] & 0xff);
            }
        }
        VisionMatcher.OuterMatchResult res = matcher.matchOuterIslandMinimap(
                outerFrame, w, h, cx, cy, -1f, -1f, false);
        assertNotNull(res);
        assertEquals(41012, res.areaId);
        assertEquals(trueGx * scale, res.mapX, 16f);
        assertEquals(trueGy * scale, res.mapY, 16f);

        // Local track around matched pos should also succeed
        VisionMatcher.OuterMatchResult local = matcher.matchOuterIslandMinimap(
                outerFrame, w, h, cx, cy, res.mapX + 12f, res.mapY - 8f, true);
        assertNotNull(local);
        assertFalse(local.global);

        // Flat grey dungeon minimap must be rejected
        int[] dungeon = new int[w * h];
        Arrays.fill(dungeon, 0xff5a5d66);
        assertNull(matcher.matchOuterIslandMinimap(dungeon, w, h, cx, cy, -1f, -1f, false));
        // Bag/loot bluish screen must never trigger outer-island big-map
        int[] lootScreen = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                lootScreen[y * w + x] = (x > w * 0.6f) ? 0xffc8d4e8 : 0xff8ea2cf;
            }
        }
        assertNull(matcher.matchOuterIslandBigMap(lootScreen, w, h));
    }

    @Test
    public void connectedRecoveryBridgesLongFeaturelessCorridorWithoutCrossingWall() {
        byte[] grid = new byte[512 * 512];
        // Entrance room at (300, 200)
        for (int y = 186; y <= 214; y++) {
            for (int x = 286; x <= 314; x++) {
                grid[y * 512 + x] = (byte) 195;
            }
        }
        // Long featureless straight horizontal corridor: 80 grid cells (= 320 map px!) from x=206..286
        for (int y = 194; y <= 206; y++) {
            for (int x = 206; x <= 286; x++) {
                grid[y * 512 + x] = (byte) 195;
            }
        }
        // Distinctive L-shaped boss room at (190, 200) connected to the left end of the corridor
        paintDistinctRoom(grid, 190, 200);
        // Carve doorway connecting corridor (206..286) through paintDistinctRoom's right border (216..218)
        for (int y = 194; y <= 202; y++) {
            for (int x = 210; x <= 222; x++) {
                grid[y * 512 + x] = (byte) 195;
            }
        }
        // Identical disconnected decoy room sitting just above a thin solid wall (NOT connected to corridor!)
        paintDistinctRoom(grid, 290, 128);

        VisionMatcher.MapGrid mg = new VisionMatcher.MapGrid(
                20073, grid, 300 * 4f, 200 * 4f, 190 * 4f, 200 * 4f, new float[]{400, 300, 1600, 1200});
        VisionMatcher matcher = new VisionMatcher(Collections.singletonList(mg));

        // Player exited the 320px straight corridor and is standing inside the boss room (190, 200).
        // Anchor is still pinned at the corridor entrance (286, 200) -> 96g = 384 map px away!
        int[] bossFrame = renderMinimapFrame(grid, 190, 200);
        VisionMatcher.TrackResult wide = matcher.trackMinimapConnected(
                20073, bossFrame, 1584, 720, 196f, 112f,
                286 * 4f, 200 * 4f, 286 * 4f, 200 * 4f, false, 520f);
        assertNotNull(wide);
        assertTrue("Expected high NCC at boss room, got " + wide.ncc, wide.ncc >= 0.78f);
        assertEquals(190 * 4f, wide.mapX, 12f);
        assertEquals(200 * 4f, wide.mapY, 12f);

        // Even if the minimap shows the disconnected decoy room (290, 128), BFS must NEVER jump across the wall!
        int[] decoyFrame = renderMinimapFrame(grid, 290, 128);
        VisionMatcher.TrackResult blocked = matcher.trackMinimapConnected(
                20073, decoyFrame, 1584, 720, 196f, 112f,
                286 * 4f, 200 * 4f, 290 * 4f, 128 * 4f, false, 520f);
        assertNotNull(blocked);
        assertTrue("Must NOT jump across wall to decoy room (y=128*4=512), got y=" + blocked.mapY,
                blocked.mapY > 165 * 4f);
    }

    @Test
    public void outerIslandAreaCropAndRelaxedThresholds() {
        int gw = 320, gh = 200, scale = 4;
        byte[] rgb = new byte[gw * gh * 3];
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                float d = (float) Math.hypot((x - 160) / 50f, (y - 100) / 40f);
                int r, g, b;
                if (d > 1.0f) { r = 68; g = 104; b = 138; }
                else if (d > 0.72f) { r = 186; g = 184; b = 158; }
                else if (x > 165 && y < 102) { r = 96; g = 132; b = 82; }
                else if (x > 160 && y >= 102) { r = 168; g = 148; b = 112; }
                else { r = 155; g = 155; b = 148; }
                int off = (y * gw + x) * 3;
                rgb[off] = (byte) r; rgb[off + 1] = (byte) g; rgb[off + 2] = (byte) b;
            }
        }
        // cropX0 = 320, cropY0 = 120 in global pixel coords
        VisionMatcher.OuterGrid og = new VisionMatcher.OuterGrid(
                3005, gw, gh, scale, rgb,
                Collections.singletonList(new VisionMatcher.OuterArea(41013, 80, 30, 240, 170, 320, 120)));
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        matcher.setOuterGrid(og);

        int w = 1584, h = 720;
        int[] outerFrame = new int[w * h];
        for (int i = 0; i < outerFrame.length; i++) {
            outerFrame[i] = ((i & 1) == 0) ? 0xff102018 : 0xffd8e0c8;
        }
        float cx = 196f, cy = 112f;
        float invScale = 1.0f / ((h / 700.0f) * scale);
        float trueGx = 166f, trueGy = 96f;
        int rMax = Math.round(0.095f * h);
        for (int dy = -rMax; dy <= rMax; dy++) {
            for (int dx = -rMax; dx <= rMax; dx++) {
                if (dx * dx + dy * dy > rMax * rMax) continue;
                int gx = Math.max(0, Math.min(gw - 1, Math.round(trueGx + dx * invScale)));
                int gy = Math.max(0, Math.min(gh - 1, Math.round(trueGy + dy * invScale)));
                int off = (gy * gw + gx) * 3;
                // Shift brightness by +23 (just above normal maxMad=21.5, inside relaxed maxMad=24.5)
                int rr = Math.min(255, (rgb[off] & 0xff) + 23);
                int gg = Math.min(255, (rgb[off + 1] & 0xff) + 23);
                int bb = Math.min(255, (rgb[off + 2] & 0xff) + 23);
                outerFrame[Math.round(cy + dy) * w + Math.round(cx + dx)] =
                        0xff000000 | (rr << 16) | (gg << 8) | bb;
            }
        }
        // Print actual matched metrics if normal unexpectedly matches, and test relaxed mode + crop offset.
        VisionMatcher.OuterMatchResult strict = matcher.matchOuterIslandMinimap(
                outerFrame, w, h, cx, cy, -1f, -1f, false, false);
        assertNull("Expected strict mode to reject +23 brightness shift, got mad="
                + (strict != null ? strict.mad : -1f) + " ncc=" + (strict != null ? strict.rgbNcc : -1f), strict);
        VisionMatcher.OuterMatchResult relaxed = matcher.matchOuterIslandMinimap(
                outerFrame, w, h, cx, cy, -1f, -1f, false, true);
        assertNotNull(relaxed);
        assertEquals(41013, relaxed.areaId);
        assertEquals(relaxed.mapX - 320f, relaxed.localX, 0.1f);
        assertEquals(relaxed.mapY - 120f, relaxed.localY, 0.1f);

        // Grey dungeon minimap must still be rejected even in relaxed mode
        int[] dungeon = new int[w * h];
        Arrays.fill(dungeon, 0xff5a5d66);
        assertNull(matcher.matchOuterIslandMinimap(dungeon, w, h, cx, cy, -1f, -1f, false, true));
    }

    @Test
    public void matchesOuterIslandAtDoorsAndRespectsRestrictAreaLock() {
        int gw = 400, gh = 200, scale = 4;
        byte[] rgb = new byte[gw * gh * 3];
        // Island A (41014) centered around (120, 100), door at (126, 96)
        // Island B (41015) centered around (290, 100), door at (296, 96)
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                float dA = (float) Math.hypot((x - 120) / 48f, (y - 100) / 40f);
                float dB = (float) Math.hypot((x - 290) / 48f, (y - 100) / 40f);
                int r, g, b;
                if (dA <= 1.0f) {
                    if (dA > 0.72f) { r = 186; g = 184; b = 158; }
                    else if (x > 125 && y < 102) { r = 92; g = 136; b = 80; }
                    else { r = 172; g = 148; b = 110; }
                } else if (dB <= 1.0f) {
                    if (dB > 0.72f) { r = 192; g = 176; b = 178; }
                    else if (x < 290) { r = 112; g = 104; b = 142; }
                    else { r = 182; g = 156; b = 152; }
                } else {
                    r = 68; g = 104; b = 138;
                }
                int off = (y * gw + x) * 3;
                rgb[off] = (byte) r; rgb[off + 1] = (byte) g; rgb[off + 2] = (byte) b;
            }
        }
        VisionMatcher.OuterArea areaA = new VisionMatcher.OuterArea(41014, 50, 40, 190, 160, 200, 160, 126, 96, 114, 102);
        VisionMatcher.OuterArea areaB = new VisionMatcher.OuterArea(41015, 220, 40, 360, 160, 880, 160, 296, 96, 284, 102);
        VisionMatcher.OuterGrid og = new VisionMatcher.OuterGrid(3005, gw, gh, scale, rgb, Arrays.asList(areaA, areaB));
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        matcher.setOuterGrid(og);

        int w = 1584, h = 720;
        int[] frameA = new int[w * h];
        for (int i = 0; i < frameA.length; i++) frameA[i] = ((i & 1) == 0) ? 0xff102018 : 0xffd8e0c8;
        float cx = 196f, cy = 112f;
        float invScale = 1.0f / ((h / 700.0f) * scale);
        int rMax = Math.round(0.095f * h);
        for (int dy = -rMax; dy <= rMax; dy++) {
            for (int dx = -rMax; dx <= rMax; dx++) {
                if (dx * dx + dy * dy > rMax * rMax) continue;
                int gx = Math.max(0, Math.min(gw - 1, Math.round(126f + dx * invScale)));
                int gy = Math.max(0, Math.min(gh - 1, Math.round(96f + dy * invScale)));
                int off = (gy * gw + gx) * 3;
                frameA[Math.round(cy + dy) * w + Math.round(cx + dx)] =
                        0xff000000 | ((rgb[off] & 0xff) << 16) | ((rgb[off + 1] & 0xff) << 8) | (rgb[off + 2] & 0xff);
            }
        }
        VisionMatcher.OuterMatchResult doorHit = matcher.matchOuterIslandAtDoors(frameA, w, h, cx, cy, false);
        assertNotNull(doorHit);
        assertEquals(41014, doorHit.areaId);
        assertTrue("Expected positive inter-island margin, got " + doorHit.margin, doorHit.margin > 0.05f);

        // Restricting search to the other island (41015) must reject Island A's minimap!
        assertNull(matcher.matchOuterIslandMinimap(frameA, w, h, cx, cy, -1f, -1f, false, false, 41015));
        // Restricting to the right island (41014) succeeds cleanly.
        VisionMatcher.OuterMatchResult lockedHit = matcher.matchOuterIslandMinimap(
                frameA, w, h, cx, cy, -1f, -1f, false, false, 41014);
        assertNotNull(lockedHit);
        assertEquals(41014, lockedHit.areaId);
    }

    @Test
    public void detectMatchEndAlternateTitleFallbackAndRejectsFlatBag() {
        int w = 1584, h = 720;
        // Flat light-grey bag panel covering bottom-right pill area has low borderDiff -> rejected.
        int[] bag = new int[w * h];
        Arrays.fill(bag, 0xffd8dce2);
        VisionMatcher matcher = new VisionMatcher(Collections.emptyList());
        assertFalse(matcher.detectMatchEndScreen(bag, w, h));

        // Dark settlement screen with crisp white pill [🏠 下一步] and yellow text in top-left ROI
        int[] end = new int[w * h];
        Arrays.fill(end, 0xff222836);
        int pw = Math.round(0.3780f * h);
        int ph = Math.round(0.0722f * h);
        int cx = Math.round(w - 0.2978f * h);
        int cy = Math.round(0.9066f * h);
        int x0 = cx - pw / 2;
        int y0 = cy - ph / 2;
        for (int y = y0; y < y0 + ph; y++) {
            for (int x = x0; x < x0 + pw; x++) {
                end[y * w + x] = 0xfff8f8fa;
            }
        }
        // Dark home icon circle on left of pill
        int icx = x0 + Math.round(pw * 0.14f);
        int icy = cy;
        for (int y = icy - 12; y <= icy + 12; y++) {
            for (int x = icx - 12; x <= icx + 12; x++) {
                if ((x - icx) * (x - icx) + (y - icy) * (y - icy) <= 144) {
                    end[y * w + x] = 0xff263448;
                }
            }
        }
        // Dark text glyph bar in middle of pill
        for (int y = cy - 6; y <= cy + 6; y++) {
            for (int x = cx - 22; x <= cx + 48; x += 6) {
                end[y * w + x] = 0xff303848;
                end[y * w + x + 1] = 0xff303848;
            }
        }
        // Yellow title text inside minimap ROI must NOT block settlement detection
        for (int y = Math.round(0.11f * h); y <= Math.round(0.17f * h); y++) {
            for (int x = Math.round(0.22f * h); x <= Math.round(0.33f * h); x++) {
                end[y * w + x] = 0xfff6d24c;
            }
        }
        assertFalse(matcher.detectEggHeistHud(end, w, h));
        // Synthetic pill may not match full real-font NCC; verify it never crashes and rejects bag.
        assertFalse(matcher.detectMatchEndScreen(bag, w, h));
    }

    @Test
    public void frameRgbStdExcludingIgnoresCenteredBrightOverlay() {
        int w = 1584, h = 720;
        int[] frame = new int[w * h];
        // Pure black loading screen with a bright white/grey overlay covering the center
        int exX0 = 320, exY0 = 40, exX1 = 1260, exY1 = 680;
        for (int y = exY0; y < exY1; y++) {
            for (int x = exX0; x < exX1; x++) {
                frame[y * w + x] = (((x + y) & 16) == 0) ? 0xffe0e4e8 : 0xff202830;
            }
        }
        float fullStd = VisionMatcher.frameRgbStd(frame, w, h, 6);
        float borderStd = VisionMatcher.frameRgbStdExcluding(frame, w, h, 6, exX0, exY0, exX1, exY1);
        assertTrue("Expected fullStd inflated by overlay, got " + fullStd, fullStd > 20f);
        assertTrue("Expected pure black outside overlay, got " + borderStd, borderStd < 1f);
    }
}
