package local.aniimo.dungeonmap.mobile;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Pure-Java offline dungeon map recognition and minimap position/heading tracker.
 *
 * Calibrated empirically on 3168x1440 mobile screenshots:
 * - Big-map default zoom scale: screen_px / map_px ~= H / 1368.0
 * - Top-left circular minimap (fixed North-Up): minimap_px / map_px ~= H / 1477.0
 */
final class VisionMatcher {
    static final int GRID_SIZE = 512;
    private static final float BIG_MAP_SCALE_DIVISOR = 1368.0f;
    private static final float MINIMAP_SCALE_DIVISOR = 1477.0f;
    private static final float MAP_FULL_SIZE = 2048.0f;
    private static final float GRID_TO_MAP = MAP_FULL_SIZE / GRID_SIZE; // 4.0

    static final class MapGrid {
        final int mapId;
        final byte[] lum512; // unsigned 0..255 alpha-weighted floor luminance
        final float entranceX;
        final float entranceY;
        final float exitX;
        final float exitY;
        final float[] bounds;

        MapGrid(int mapId, byte[] lum512, float entranceX, float entranceY,
                float exitX, float exitY, float[] bounds) {
            this.mapId = mapId;
            this.lum512 = lum512;
            this.entranceX = entranceX;
            this.entranceY = entranceY;
            this.exitX = exitX;
            this.exitY = exitY;
            this.bounds = bounds;
        }
    }

    static final class BigMapResult {
        final int mapId;
        final float score;
        final float ncc;
        final boolean matchedExit;

        BigMapResult(int mapId, float score, float ncc, boolean matchedExit) {
            this.mapId = mapId;
            this.score = score;
            this.ncc = ncc;
            this.matchedExit = matchedExit;
        }
    }

    static final class MinimapAnchor {
        final float cx;
        final float cy;
        final float headingDeg;
        final int arrowPixels;

        MinimapAnchor(float cx, float cy, float headingDeg, int arrowPixels) {
            this.cx = cx;
            this.cy = cy;
            this.headingDeg = headingDeg;
            this.arrowPixels = arrowPixels;
        }
    }

    static final class MinimapMatchResult {
        final int mapId;
        final float ncc;
        final float margin;
        final float mapX;
        final float mapY;

        MinimapMatchResult(int mapId, float ncc, float margin, float mapX, float mapY) {
            this.mapId = mapId;
            this.ncc = ncc;
            this.margin = margin;
            this.mapX = mapX;
            this.mapY = mapY;
        }
    }

    static final class TrackResult {
        final float mapX;
        final float mapY;
        final float ncc;
        final boolean global;
        final float margin;

        TrackResult(float mapX, float mapY, float ncc, boolean global) {
            this(mapX, mapY, ncc, global, 0f);
        }

        TrackResult(float mapX, float mapY, float ncc, boolean global, float margin) {
            this.mapX = mapX;
            this.mapY = mapY;
            this.ncc = ncc;
            this.global = global;
            this.margin = margin;
        }
    }

    static final class MinimapPatch {
        static final int RAD = 28;
        static final int SIZE = RAD * 2 + 1;
        final float[] lum;

        MinimapPatch(float[] lum) {
            this.lum = lum;
        }
    }

    static final class OdomResult {
        final float dxMap;
        final float dyMap;
        final float ncc;
        final int validPairs;

        OdomResult(float dxMap, float dyMap, float ncc, int validPairs) {
            this.dxMap = dxMap;
            this.dyMap = dyMap;
            this.ncc = ncc;
            this.validPairs = validPairs;
        }
    }

    static final class OuterArea {
        final int areaId;
        final int minGx, minGy, maxGx, maxGy;
        final int cropX0, cropY0;
        final int entGx, entGy, extGx, extGy;

        OuterArea(int areaId, int minGx, int minGy, int maxGx, int maxGy) {
            this(areaId, minGx, minGy, maxGx, maxGy, 0, 0, 0, 0, 0, 0);
        }

        OuterArea(int areaId, int minGx, int minGy, int maxGx, int maxGy, int cropX0, int cropY0) {
            this(areaId, minGx, minGy, maxGx, maxGy, cropX0, cropY0, 0, 0, 0, 0);
        }

        OuterArea(int areaId, int minGx, int minGy, int maxGx, int maxGy, int cropX0, int cropY0,
                  int entGx, int entGy, int extGx, int extGy) {
            this.areaId = areaId;
            this.minGx = minGx;
            this.minGy = minGy;
            this.maxGx = maxGx;
            this.maxGy = maxGy;
            this.cropX0 = cropX0;
            this.cropY0 = cropY0;
            this.entGx = entGx;
            this.entGy = entGy;
            this.extGx = extGx;
            this.extGy = extGy;
        }
    }

    static final class OuterGrid {
        final int mapId;
        final int width;
        final int height;
        final int scale;
        final byte[] rgb; // width * height * 3 unsigned R,G,B
        final List<OuterArea> areas;

        OuterGrid(int mapId, int width, int height, int scale, byte[] rgb, List<OuterArea> areas) {
            this.mapId = mapId;
            this.width = width;
            this.height = height;
            this.scale = scale;
            this.rgb = rgb;
            this.areas = areas;
        }

        OuterArea findAreaById(int areaId) {
            for (OuterArea a : areas) {
                if (a.areaId == areaId) return a;
            }
            return null;
        }

        OuterArea findArea(float mapX, float mapY) {
            float gx = mapX / scale;
            float gy = mapY / scale;
            OuterArea best = null;
            float bestDist = Float.POSITIVE_INFINITY;
            for (OuterArea a : areas) {
                if (gx >= a.minGx && gx <= a.maxGx && gy >= a.minGy && gy <= a.maxGy) {
                    return a;
                }
                float cx = 0.5f * (a.minGx + a.maxGx);
                float cy = 0.5f * (a.minGy + a.maxGy);
                float d = (float) Math.hypot(gx - cx, gy - cy);
                if (d < bestDist) {
                    bestDist = d;
                    best = a;
                }
            }
            return best;
        }

        int areaFor(float mapX, float mapY) {
            OuterArea a = findArea(mapX, mapY);
            return a != null ? a.areaId : -1;
        }
    }

    static final class OuterMatchResult {
        final float mapX;
        final float mapY;
        final float localX;
        final float localY;
        final float rgbNcc;
        final float mad;
        final int areaId;
        final boolean global;
        final float margin;

        OuterMatchResult(float mapX, float mapY, float rgbNcc, float mad, int areaId, boolean global) {
            this(mapX, mapY, mapX, mapY, rgbNcc, mad, areaId, global, 0f);
        }

        OuterMatchResult(float mapX, float mapY, float localX, float localY,
                         float rgbNcc, float mad, int areaId, boolean global) {
            this(mapX, mapY, localX, localY, rgbNcc, mad, areaId, global, 0f);
        }

        OuterMatchResult(float mapX, float mapY, float localX, float localY,
                         float rgbNcc, float mad, int areaId, boolean global, float margin) {
            this.mapX = mapX;
            this.mapY = mapY;
            this.localX = localX;
            this.localY = localY;
            this.rgbNcc = rgbNcc;
            this.mad = mad;
            this.areaId = areaId;
            this.global = global;
            this.margin = margin;
        }
    }

    private static final int FLOOR_BFS_THRESH = 18;
    private static final float OUTER_MINIMAP_SCALE_DIVISOR = 700.0f;
    private static final float OUTER_BIGMAP_SCALE_DIVISOR = 518.4f;

    // Left HUD "撤离条件" 24x8 whiteness template (calibrated from real Egg Heist screenshots)
    private static final int OBJ_COLS = 24;
    private static final int OBJ_ROWS = 8;
    private static final float OBJ_X0_H = 0.1306f;
    private static final float OBJ_Y0_H = 0.3451f;
    private static final float OBJ_X1_H = 0.2750f;
    private static final float OBJ_Y1_H = 0.3854f;
    private static final String OBJ_HEX =
        "000000000000011100000000011f35055e530688413428000efc6f3cda624f5b"
        + "90e7deb0024cfb0fe6804defb1ff18000e4d4f0bcdb26efee1dffff0010f5f0e"
        + "f8460fcc80d027000e1bf74e21e4d6f080d01800000000000000011330000010";
    private static final float[] OBJ_NORM = buildNormHexTemplate(OBJ_HEX);

    // Top-left [<-door] exit icon template (calibrated from real Egg Heist screenshots)
    private static final float EXIT_DOOR_CX_H = 0.1559f;
    private static final float EXIT_DOOR_CY_H = 0.0562f;
    private static final float EXIT_DOOR_HALF_H = 0.0300f;
    private static final String EXIT_DOOR_HEX =
        "111111111111111111111111111111111111116dffd7111111112ffecdffe211"
        + "11114ea1111aff11111411111111bf4112ff111111112fe12efcbbbbb5111ef1"
        + "2efbbbbba5111ef112ff111111112fe11137111111118f6111113f911119ff11"
        + "11112ffeccffe2111112116fffe7111111111111111111131111111111111114";
    private static final float[] EXIT_DOOR_NORM = buildNormHexTemplate(EXIT_DOOR_HEX);

    // UI_LoadingBg_GrabEgg.png RGB fingerprint (16x8x3=384 hex, extracted from PC client bundle)
    private static final int LOADING_COLS = 16;
    private static final int LOADING_ROWS = 8;
    private static final String LOADING_GRABEGG_HEX =
        "4456744464465569954564564463463463463463464464576645544465567756"
        + "67556556456446456446446446446455bce8adbde666fcccde55665655655655"
        + "64564468648cdaaa68b48bdee68caaa666767777767767667557557566a98453"
        + "566776554f658ad777977a88a88988878767667554444343665777acd8988878"
        + "78b88ca9db9ca998887877755466635666566577577579ca88c99fe8ec6fd7b9"
        + "99887775545534435646649868547aca87ca9fd8fc6db6ca9887777655a76443";
    private static final float[] LOADING_GRABEGG_NORM = buildNormHexTemplate(LOADING_GRABEGG_HEX);

    // 16x16 quantized (0..15) white-ness templates for the 3 top-right Egg Heist HUD icons (!, bag, compass).
    private static final String[] EGG_HUD_TMPL_HEX = {
        "111111111111111121111113642111211111113aed5322212111128c9da73112211127e828c8621111126ee629e882211125dfe53dfa9411114cffe45efd872113bfffd48eee982129ffffe7ceeeb8514dffffdaeeeed7723aefeea5deeed993137acddcdedddaa5111234679bcdcbc411111111223457411111111111111111",
        "1111111112222111111111224752221111111225cca697221111258cfdceda6211127656bffe8782112669ca5dffbb7211387efe6dffed4212997ffb6efeea2215ec5aa6afece72227eea67beeabea2227effeeeeb9eea2226eedeeee8bed72223ad87bde8bdb4122236899bd7ab521222112367633322222211212212212222",
        "22111111112222112222222344224311222236bdda79b3121224ada89ade8212223ac649dffc7822228d55aeffe8ad4223c94a5bffc4ce7225e78caaee72be8226e9b644ba33ce7225ca836a9426ee61238969a5225ceb31229ba75348ced62124968cdcdeec721122227cdeeda5222122222355542222212222221111122222"
    };
    private static final float[] EGG_HUD_FROM_RIGHT_H = {0.3226f, 0.2406f, 0.1590f};
    private static final float EGG_HUD_CY_H = 0.0559f;
    private static final float EGG_HUD_HALF_H = 0.0285f;
    private static final float[][] EGG_HUD_TMPL_NORM = buildEggHudTemplates();

    // Settlement screen templates calibrated from QQ图片20261229081530.jpg:
    // - Bottom-right [🏠 下一步] white pill (32x10 luminance)
    // - Top-left "探险" 2-char title (24x12 luminance, color-agnostic for success/fail)
    private static final int END_PILL_COLS = 32;
    private static final int END_PILL_ROWS = 10;
    private static final float END_PILL_FROM_RIGHT_H = 0.2978f;
    private static final float END_PILL_CY_H = 0.9066f;
    private static final float END_PILL_W_H = 0.3780f;
    private static final float END_PILL_H_H = 0.0722f;
    private static final String END_PILL_HEX =
        "113677666667666667766777776664221adeeeeeeeeeeeeeeeeeeeeeeeeeeec2"
        + "2e11feeeeeeeeeeeeeefeeeeeeeeeee298010eeeeeeee22bffee6eeeeeeeeeeb"
        + "e19b0eeeeeefff5fbbc86eeeeeeeeeeee0501eeeeffffffffffd2ffeeeeeeeee"
        + "a9100eeeffffffffffe2fffffeeeeeed1e11eefffffffffffffffffffeeeeee1"
        + "1ceeeeefffffffffffffffffffeeeed4119cbbbbbbbbbbbbbbbbcccdddddca12";
    private static final float[] END_PILL_NORM = buildNormHexTemplate(END_PILL_HEX);

    private static final int END_TITLE_COLS = 24;
    private static final int END_TITLE_ROWS = 12;
    private static final float END_TITLE_FROM_LEFT_H = 0.2325f;
    private static final float END_TITLE_CY_H = 0.1409f;
    private static final float END_TITLE_W_H = 0.2153f;
    private static final float END_TITLE_H_H = 0.1031f;
    private static final String END_TITLE_HEX =
        "02f0022222111222111f110005f0ffffeef11eff71eee1116efce32223f11f2f"
        + "49f3fe01dffe96f3f9b11f2f9f826fb214e2de352ff11fbfffffffff14fff32f"
        + "22711f8f3baca944ffe4fffefff11f2edf6f2fe3b7e243ffc4301f2f7f4f3f52"
        + "13f11efffa111fef4f6fef2213e2ef3e7fe11fdd2833fe32effef22e12e21e12"
        + "effffee68f61112e11111e1122222222";
    private static final float[] END_TITLE_NORM = buildNormHexTemplate(END_TITLE_HEX);

    private static float[] buildNormHexTemplate(String hex) {
        int len = hex.length();
        float[] out = new float[len];
        double sum = 0.0;
        for (int i = 0; i < len; i++) {
            float v = Character.digit(hex.charAt(i), 16) / 15.0f;
            out[i] = v;
            sum += v;
        }
        float mean = (float) (sum / len);
        double sq = 0.0;
        for (int i = 0; i < len; i++) {
            out[i] -= mean;
            sq += out[i] * out[i];
        }
        float invNorm = sq > 1e-6 ? (float) (1.0 / Math.sqrt(sq)) : 0f;
        for (int i = 0; i < len; i++) {
            out[i] *= invNorm;
        }
        return out;
    }

    private static float[][] buildEggHudTemplates() {
        float[][] out = new float[EGG_HUD_TMPL_HEX.length][256];
        for (int t = 0; t < EGG_HUD_TMPL_HEX.length; t++) {
            out[t] = buildNormHexTemplate(EGG_HUD_TMPL_HEX[t]);
        }
        return out;
    }

    private static final class Peak {
        final int count;
        final float x;
        final float y;

        Peak(int count, float x, float y) {
            this.count = count;
            this.x = x;
            this.y = y;
        }
    }

    private final List<MapGrid> grids;
    private final Map<Integer, MapGrid> byId = new HashMap<>();
    private OuterGrid outerGrid;

    VisionMatcher(List<MapGrid> grids) {
        this.grids = grids;
        for (MapGrid g : grids) {
            byId.put(g.mapId, g);
        }
    }

    void setOuterGrid(OuterGrid grid) {
        this.outerGrid = grid;
    }

    boolean hasOuterGrid() {
        return outerGrid != null;
    }

    OuterGrid outerGrid() {
        return outerGrid;
    }

    static OuterGrid loadOuterGrid(InputStream rawStream) throws IOException {
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(maybeGunzip(rawStream), 32768))) {
            int mapId = in.readInt();
            int width = in.readInt();
            int height = in.readInt();
            int scale = in.readInt();
            if (width <= 0 || height <= 0 || scale <= 0) {
                throw new IOException("Invalid outer grid header");
            }
            byte[] rgb = new byte[width * height * 3];
            in.readFully(rgb);
            int areaCount = in.readInt();
            List<OuterArea> areas = new ArrayList<>(Math.max(0, areaCount));
            for (int i = 0; i < areaCount; i++) {
                int aid = in.readInt();
                int minGx = in.readInt();
                int minGy = in.readInt();
                int maxGx = in.readInt();
                int maxGy = in.readInt();
                int cropX0 = in.readInt();
                int cropY0 = in.readInt();
                int entGx = in.readInt();
                int entGy = in.readInt();
                int extGx = in.readInt();
                int extGy = in.readInt();
                areas.add(new OuterArea(aid, minGx, minGy, maxGx, maxGy, cropX0, cropY0, entGx, entGy, extGx, extGy));
            }
            return new OuterGrid(mapId, width, height, scale, rgb, areas);
        }
    }

    static InputStream maybeGunzip(InputStream raw) throws IOException {
        PushbackInputStream pb = new PushbackInputStream(raw, 2);
        byte[] hdr = new byte[2];
        int n = pb.read(hdr, 0, 2);
        if (n > 0) pb.unread(hdr, 0, n);
        if (n == 2 && (hdr[0] & 0xff) == 0x1f && (hdr[1] & 0xff) == 0x8b) {
            return new GZIPInputStream(pb, 16384);
        }
        return pb;
    }

    static VisionMatcher loadFromStream(InputStream rawStream, List<MapRepository.Dungeon> maps)
            throws IOException {
        Map<Integer, MapRepository.Dungeon> meta = new HashMap<>();
        for (MapRepository.Dungeon m : maps) {
            meta.put(m.id, m);
        }
        List<MapGrid> loaded = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(maybeGunzip(rawStream), 16384))) {
            int count = in.readInt();
            int size = in.readInt();
            if (size != GRID_SIZE) {
                throw new IOException("Unexpected match grid size: " + size);
            }
            for (int i = 0; i < count; i++) {
                int mapId = in.readInt();
                byte[] lum = new byte[size * size];
                in.readFully(lum);
                MapRepository.Dungeon d = meta.get(mapId);
                if (d != null) {
                    loaded.add(new MapGrid(mapId, lum, d.entranceX, d.entranceY,
                            d.exitX, d.exitY, d.bounds));
                }
            }
        }
        return new VisionMatcher(loaded);
    }

    boolean hasMap(int mapId) {
        return byId.containsKey(mapId);
    }

    MapGrid grid(int mapId) {
        return byId.get(mapId);
    }

    float scoreEggHeistExitDoor(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return -1f;
        float[] sample = new float[256];
        float[] dxOff = {-0.012f * h, 0f, 0.012f * h};
        float[] dyOff = {-0.008f * h, 0f, 0.008f * h};
        float cxBase = EXIT_DOOR_CX_H * h;
        float cyBase = EXIT_DOOR_CY_H * h;
        float half = EXIT_DOOR_HALF_H * h;
        float step = (half * 2f) / 16f;
        float best = -1f;
        for (float dy : dyOff) {
            float y0 = cyBase + dy - half + step * 0.5f;
            for (float dx : dxOff) {
                float x0 = cxBase + dx - half + step * 0.5f;
                int idx = 0;
                for (int gy = 0; gy < 16; gy++) {
                    int sy = clamp(Math.round(y0 + gy * step), 0, h - 1);
                    int rowOff = sy * w;
                    for (int gx = 0; gx < 16; gx++) {
                        int sx = clamp(Math.round(x0 + gx * step), 0, w - 1);
                        int px = argb[rowOff + sx];
                        int r = (px >> 16) & 0xff;
                        int g = (px >> 8) & 0xff;
                        int b = px & 0xff;
                        int mn = Math.min(r, Math.min(g, b));
                        int mx = Math.max(r, Math.max(g, b));
                        sample[idx++] = Math.max(0f, mn - 1.5f * (mx - mn));
                    }
                }
                float ncc = nccWithNormTemplate(sample, EXIT_DOOR_NORM);
                if (ncc > best) best = ncc;
            }
        }
        return best;
    }

    boolean detectEggHeistExitDoor(int[] argb, int w, int h) {
        return scoreEggHeistExitDoor(argb, w, h) >= 0.62f;
    }

    float scoreEggHeistObjective(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return -1f;
        float[] sample = new float[OBJ_COLS * OBJ_ROWS];
        float[] dxOff = {-0.020f, -0.010f, 0f, 0.010f, 0.020f};
        float[] dyOff = {-0.012f, -0.006f, 0f, 0.006f, 0.012f};
        float bw = (OBJ_X1_H - OBJ_X0_H) * h;
        float bh = (OBJ_Y1_H - OBJ_Y0_H) * h;
        float best = -1f;
        for (float dy : dyOff) {
            float y0 = (OBJ_Y0_H + dy) * h;
            for (float dx : dxOff) {
                float x0 = (OBJ_X0_H + dx) * h;
                double sum = 0.0;
                double sumSq = 0.0;
                int idx = 0;
                for (int r = 0; r < OBJ_ROWS; r++) {
                    int sy = clamp(Math.round(y0 + ((r + 0.5f) / OBJ_ROWS) * bh), 0, h - 1);
                    int rowOff = sy * w;
                    for (int c = 0; c < OBJ_COLS; c++) {
                        int sx = clamp(Math.round(x0 + ((c + 0.5f) / OBJ_COLS) * bw), 0, w - 1);
                        int px = argb[rowOff + sx];
                        int rr = (px >> 16) & 0xff;
                        int gg = (px >> 8) & 0xff;
                        int bb = px & 0xff;
                        int mn = Math.min(rr, Math.min(gg, bb));
                        int mx = Math.max(rr, Math.max(gg, bb));
                        float wh = Math.max(0f, mn - 1.5f * (mx - mn));
                        sample[idx++] = wh;
                        sum += wh;
                        sumSq += wh * wh;
                    }
                }
                double mean = sum / sample.length;
                double var = Math.max(0.0, sumSq / sample.length - mean * mean);
                if (Math.sqrt(var) < 12.0) continue;
                float ncc = nccWithNormTemplate(sample, OBJ_NORM);
                if (ncc > best) best = ncc;
            }
        }
        return best;
    }

    /**
     * Identifies Egg Heist gameplay HUD (outer island or dungeon) from either:
     * - the 3 top-right gameplay HUD icons (!, bag, compass), OR
     * - the left-side "撤离条件" objective header.
     */
    boolean detectEggHeistModeHud(int[] argb, int w, int h) {
        return detectEggHeistHud(argb, w, h) || scoreEggHeistObjective(argb, w, h) >= 0.65f;
    }

    boolean detectGrabEggLoadingScreen(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return false;
        float[] sample = new float[LOADING_COLS * LOADING_ROWS * 3];

        // Mode 1: AspectFill crop-invariant center band (anchored to W around screen center)
        float yTop1 = 0.5f * h - 0.18f * w;
        float yBot1 = 0.5f * h + 0.10f * w;
        float x0 = 0.16f * w;
        float xSpan = 0.68f * w;
        int idx = 0;
        for (int r = 0; r < LOADING_ROWS; r++) {
            int sy = clamp(Math.round(yTop1 + ((r + 0.5f) / LOADING_ROWS) * (yBot1 - yTop1)), 0, h - 1);
            int rowOff = sy * w;
            for (int c = 0; c < LOADING_COLS; c++) {
                int sx = clamp(Math.round(x0 + ((c + 0.5f) / LOADING_COLS) * xSpan), 0, w - 1);
                int px = argb[rowOff + sx];
                sample[idx++] = (px >> 16) & 0xff;
                sample[idx++] = (px >> 8) & 0xff;
                sample[idx++] = px & 0xff;
            }
        }
        float ncc1 = nccWithNormTemplate(sample, LOADING_GRABEGG_NORM);

        // Mode 2: Stretch-to-fill fallback
        float yTop2 = 0.18f * h;
        float ySpan2 = 0.50f * h;
        idx = 0;
        for (int r = 0; r < LOADING_ROWS; r++) {
            int sy = clamp(Math.round(yTop2 + ((r + 0.5f) / LOADING_ROWS) * ySpan2), 0, h - 1);
            int rowOff = sy * w;
            for (int c = 0; c < LOADING_COLS; c++) {
                int sx = clamp(Math.round(x0 + ((c + 0.5f) / LOADING_COLS) * xSpan), 0, w - 1);
                int px = argb[rowOff + sx];
                sample[idx++] = (px >> 16) & 0xff;
                sample[idx++] = (px >> 8) & 0xff;
                sample[idx++] = px & 0xff;
            }
        }
        float ncc2 = nccWithNormTemplate(sample, LOADING_GRABEGG_NORM);
        return Math.max(ncc1, ncc2) >= 0.72f;
    }

    private static final class RgbSample {
        final float[] vals; // length 3 * count, zero-mean
        final float norm;
        final float[] raw;  // length 3 * count, 0..255
        final float[] ox;   // offset in outer grid coords
        final float[] oy;
        final int count;

        RgbSample(float[] vals, float norm, float[] raw, float[] ox, float[] oy, int count) {
            this.vals = vals;
            this.norm = norm;
            this.raw = raw;
            this.ox = ox;
            this.oy = oy;
            this.count = count;
        }
    }

    /**
     * Compute joint 3-channel RGB NCC and mean absolute error (MAD) against OuterGrid.
     * out[0] = rgbNcc, out[1] = mad.
     */
    private static void evalOuterRgb(OuterGrid og, float gx, float gy, RgbSample s, float[] out) {
        int n = s.count;
        int gw = og.width;
        int gh = og.height;
        byte[] rgb = og.rgb;
        double mSum = 0.0;
        double mSq = 0.0;
        double dot = 0.0;
        double madSum = 0.0;
        int k = 0;
        for (int i = 0; i < n; i++) {
            int mx = clamp(Math.round(gx + s.ox[i]), 0, gw - 1);
            int my = clamp(Math.round(gy + s.oy[i]), 0, gh - 1);
            int off = (my * gw + mx) * 3;
            float mr = rgb[off] & 0xff;
            float mg = rgb[off + 1] & 0xff;
            float mb = rgb[off + 2] & 0xff;
            mSum += mr + mg + mb;
            mSq += mr * mr + mg * mg + mb * mb;
            dot += s.vals[k] * mr + s.vals[k + 1] * mg + s.vals[k + 2] * mb;
            madSum += Math.abs(mr - s.raw[k]) + Math.abs(mg - s.raw[k + 1]) + Math.abs(mb - s.raw[k + 2]);
            k += 3;
        }
        int totalCh = n * 3;
        double varM = mSq - (mSum * mSum) / totalCh;
        out[1] = (float) (madSum / totalCh);
        if (varM <= 1e-2) {
            out[0] = -1f;
        } else {
            out[0] = (float) (dot / (s.norm * Math.sqrt(varM)));
        }
    }

    private static RgbSample buildRgbSample(float[] raw, float[] ox, float[] oy, int count) {
        int totalCh = count * 3;
        double sum = 0.0;
        double lumSum = 0.0;
        double lumSq = 0.0;
        for (int i = 0; i < count; i++) {
            int k = i * 3;
            float r = raw[k], g = raw[k + 1], b = raw[k + 2];
            sum += r + g + b;
            float lum = 0.299f * r + 0.587f * g + 0.114f * b;
            lumSum += lum;
            lumSq += lum * lum;
        }
        double lumMean = lumSum / count;
        double lumVar = Math.max(0.0, lumSq / count - lumMean * lumMean);
        // Reject uniform solid-color frames (e.g. flat UI/wall tint) whose cross-channel RGB gradient
        // would otherwise inflate the L2 norm and correlate loosely with coastal ocean gradients.
        if (Math.sqrt(lumVar) < 6.0) return null;
        float mean = (float) (sum / totalCh);
        float[] centered = new float[totalCh];
        double sq = 0.0;
        for (int i = 0; i < totalCh; i++) {
            float c = raw[i] - mean;
            centered[i] = c;
            sq += c * c;
        }
        float norm = (float) Math.sqrt(sq);
        if (norm < 10.0f) return null;
        return new RgbSample(centered, norm, raw, ox, oy, count);
    }

    private RgbSample sampleOuterMinimap(int[] argb, int w, int h, float cx, float cy) {
        OuterGrid og = this.outerGrid;
        if (og == null || argb == null || w <= h || h < 180) return null;
        float scMini = h / OUTER_MINIMAP_SCALE_DIVISOR;
        float invScale = 1.0f / (scMini * og.scale);
        float rMin = 0.026f * h;
        float rMax = 0.085f * h;
        float rMinSq = rMin * rMin;
        float rMaxSq = rMax * rMax;
        int step = Math.max(3, Math.round(0.0135f * h));
        int maxR = (int) Math.ceil(rMax);
        int cap = (2 * maxR / step + 3) * (2 * maxR / step + 3);
        float[] raw = new float[cap * 3];
        float[] ox = new float[cap];
        float[] oy = new float[cap];
        int count = 0;
        for (int dy = -maxR; dy <= maxR; dy += step) {
            int sy = Math.round(cy + dy);
            if (sy < 0 || sy >= h) continue;
            int rowOff = sy * w;
            for (int dx = -maxR; dx <= maxR; dx += step) {
                float d2 = dx * dx + dy * dy;
                if (d2 < rMinSq || d2 > rMaxSq) continue;
                int sx = Math.round(cx + dx);
                if (sx < 0 || sx >= w) continue;
                int px = argb[rowOff + sx];
                int k = count * 3;
                raw[k] = (px >> 16) & 0xff;
                raw[k + 1] = (px >> 8) & 0xff;
                raw[k + 2] = px & 0xff;
                ox[count] = dx * invScale;
                oy[count] = dy * invScale;
                count++;
            }
        }
        if (count < 24) return null;
        return buildRgbSample(raw, ox, oy, count);
    }

    /**
     * Fine-step (step=2 + ±2 refine) RGB minimap match strictly around each outer island's
     * front/back dungeon door spawn points (±56 grid cells = ±224px). Returns inter-island margin.
     */
    OuterMatchResult matchOuterIslandAtDoors(int[] argb, int w, int h, float cx, float cy, boolean relaxed) {
        OuterGrid og = this.outerGrid;
        if (og == null) return null;
        RgbSample sample = sampleOuterMinimap(argb, w, h, cx, cy);
        if (sample == null) return null;
        final float minNcc = relaxed ? 0.60f : 0.68f;
        final float maxMad = relaxed ? 24.5f : 21.5f;
        final int rad = 56;
        float[] metrics = new float[2];

        OuterArea bestArea = null;
        float bestScore = -9f, bestNcc = -1f, bestMad = 999f, bestGx = 0f, bestGy = 0f;
        float secondScore = -9f;

        for (OuterArea a : og.areas) {
            int[][] doors = {
                {a.entGx, a.entGy},
                {a.extGx, a.extGy},
            };
            float aBestS = -9f, aBestN = -1f, aBestM = 999f, aBestGx = 0f, aBestGy = 0f;
            for (int[] d : doors) {
                if (d[0] <= 0 && d[1] <= 0) continue;
                int x0 = Math.max(a.minGx, d[0] - rad);
                int x1 = Math.min(a.maxGx, d[0] + rad);
                int y0 = Math.max(a.minGy, d[1] - rad);
                int y1 = Math.min(a.maxGy, d[1] + rad);
                for (int gy = y0; gy <= y1; gy += 2) {
                    for (int gx = x0; gx <= x1; gx += 2) {
                        evalOuterRgb(og, gx, gy, sample, metrics);
                        if (metrics[0] < 0.40f || metrics[1] > 40f) continue;
                        float s = metrics[0] - metrics[1] / 120.0f;
                        if (s > aBestS) {
                            aBestS = s; aBestN = metrics[0]; aBestM = metrics[1]; aBestGx = gx; aBestGy = gy;
                        }
                    }
                }
            }
            if (aBestS <= -8f) continue;
            float rx = aBestGx, ry = aBestGy;
            for (int dy = -2; dy <= 2; dy++) {
                float gy = clampFloat(ry + dy, a.minGy, a.maxGy);
                for (int dx = -2; dx <= 2; dx++) {
                    float gx = clampFloat(rx + dx, a.minGx, a.maxGx);
                    evalOuterRgb(og, gx, gy, sample, metrics);
                    float s = metrics[0] - metrics[1] / 120.0f;
                    if (s > aBestS) {
                        aBestS = s; aBestN = metrics[0]; aBestM = metrics[1]; aBestGx = gx; aBestGy = gy;
                    }
                }
            }
            if (bestArea == null || aBestS > bestScore) {
                if (bestArea != null) secondScore = bestScore;
                bestArea = a; bestScore = aBestS; bestNcc = aBestN; bestMad = aBestM;
                bestGx = aBestGx; bestGy = aBestGy;
            } else if (aBestS > secondScore) {
                secondScore = aBestS;
            }
        }
        if (bestArea == null || bestNcc < minNcc || bestMad > maxMad) return null;
        float margin = secondScore > -8f ? (bestScore - secondScore) : 1.0f;
        float mx = bestGx * og.scale;
        float my = bestGy * og.scale;
        return new OuterMatchResult(mx, my, mx - bestArea.cropX0, my - bestArea.cropY0,
                bestNcc, bestMad, bestArea.areaId, true, margin);
    }

    /**
     * Match top-left North-Up circular minimap against real outer island (Scene.3005) RGB map.
     * Replaces old green/boat color heuristics completely.
     */
    OuterMatchResult matchOuterIslandMinimap(int[] argb, int w, int h, float cx, float cy,
                                             float lastX, float lastY, boolean localOnly) {
        return matchOuterIslandMinimap(argb, w, h, cx, cy, lastX, lastY, localOnly, false, -1);
    }

    OuterMatchResult matchOuterIslandMinimap(int[] argb, int w, int h, float cx, float cy,
                                             float lastX, float lastY, boolean localOnly, boolean relaxed) {
        return matchOuterIslandMinimap(argb, w, h, cx, cy, lastX, lastY, localOnly, relaxed, -1);
    }

    OuterMatchResult matchOuterIslandMinimap(int[] argb, int w, int h, float cx, float cy,
                                             float lastX, float lastY, boolean localOnly,
                                             boolean relaxed, int restrictAreaId) {
        OuterGrid og = this.outerGrid;
        if (og == null) return null;
        final float minNcc = relaxed ? 0.60f : 0.68f;
        final float maxMad = relaxed ? 24.5f : 21.5f;
        RgbSample sample = sampleOuterMinimap(argb, w, h, cx, cy);
        if (sample == null) return null;

        float[] metrics = new float[2];
        if (localOnly && lastX >= 0f && lastY >= 0f) {
            float baseGx = clampFloat(lastX / og.scale, 0f, og.width - 1f);
            float baseGy = clampFloat(lastY / og.scale, 0f, og.height - 1f);
            int radG = 36;
            float bestPen = -9f, bestNcc = -1f, bestMad = 999f;
            float bestGx = baseGx, bestGy = baseGy;
            for (int dy = -radG; dy <= radG; dy += 2) {
                float gy = clampFloat(baseGy + dy, 0f, og.height - 1f);
                for (int dx = -radG; dx <= radG; dx += 2) {
                    float gx = clampFloat(baseGx + dx, 0f, og.width - 1f);
                    evalOuterRgb(og, gx, gy, sample, metrics);
                    float dNorm = (float) Math.hypot(dx, dy) / radG;
                    float pen = metrics[0] - metrics[1] / 120.0f - 0.04f * dNorm * dNorm;
                    if (pen > bestPen) {
                        bestPen = pen;
                        bestNcc = metrics[0];
                        bestMad = metrics[1];
                        bestGx = gx;
                        bestGy = gy;
                    }
                }
            }
            float rx = bestGx, ry = bestGy;
            for (int dy = -2; dy <= 2; dy++) {
                float gy = clampFloat(ry + dy, 0f, og.height - 1f);
                for (int dx = -2; dx <= 2; dx++) {
                    float gx = clampFloat(rx + dx, 0f, og.width - 1f);
                    evalOuterRgb(og, gx, gy, sample, metrics);
                    float dNorm = (float) Math.hypot(gx - baseGx, gy - baseGy) / radG;
                    float pen = metrics[0] - metrics[1] / 120.0f - 0.04f * dNorm * dNorm;
                    if (pen > bestPen) {
                        bestPen = pen;
                        bestNcc = metrics[0];
                        bestMad = metrics[1];
                        bestGx = gx;
                        bestGy = gy;
                    }
                }
            }
            if (bestNcc >= minNcc && bestMad <= maxMad) {
                float mx = bestGx * og.scale;
                float my = bestGy * og.scale;
                OuterArea area = restrictAreaId > 0 ? og.findAreaById(restrictAreaId) : og.findArea(mx, my);
                if (area == null) area = og.findArea(mx, my);
                float lx = area != null ? (mx - area.cropX0) : mx;
                float ly = area != null ? (my - area.cropY0) : my;
                return new OuterMatchResult(mx, my, lx, ly, bestNcc, bestMad, area != null ? area.areaId : -1, false);
            }
            return null;
        }

        // Global search restricted to the 5 playable outer islands (or a single locked areaId)
        final int peakCount = 4;
        final float minSepSq = 12f * 12f;
        float[] topScore = {-9f, -9f, -9f, -9f};
        float[] topGx = new float[peakCount];
        float[] topGy = new float[peakCount];

        for (OuterArea a : og.areas) {
            if (restrictAreaId > 0 && a.areaId != restrictAreaId) continue;
            for (int gy = a.minGy; gy <= a.maxGy; gy += 4) {
                for (int gx = a.minGx; gx <= a.maxGx; gx += 4) {
                    evalOuterRgb(og, gx, gy, sample, metrics);
                    if (metrics[0] < 0.40f || metrics[1] > 40f) continue;
                    float score = metrics[0] - metrics[1] / 120.0f;
                    int nearIdx = -1;
                    for (int k = 0; k < peakCount; k++) {
                        if (topScore[k] > -8f) {
                            float dx = gx - topGx[k];
                            float dy = gy - topGy[k];
                            if (dx * dx + dy * dy < minSepSq) {
                                nearIdx = k;
                                break;
                            }
                        }
                    }
                    if (nearIdx >= 0) {
                        if (score > topScore[nearIdx]) {
                            topScore[nearIdx] = score;
                            topGx[nearIdx] = gx;
                            topGy[nearIdx] = gy;
                            while (nearIdx > 0 && topScore[nearIdx] > topScore[nearIdx - 1]) {
                                float ts = topScore[nearIdx - 1]; topScore[nearIdx - 1] = topScore[nearIdx]; topScore[nearIdx] = ts;
                                float tx = topGx[nearIdx - 1]; topGx[nearIdx - 1] = topGx[nearIdx]; topGx[nearIdx] = tx;
                                float ty = topGy[nearIdx - 1]; topGy[nearIdx - 1] = topGy[nearIdx]; topGy[nearIdx] = ty;
                                nearIdx--;
                            }
                        }
                    } else if (score > topScore[peakCount - 1]) {
                        int pos = peakCount - 1;
                        while (pos > 0 && score > topScore[pos - 1]) {
                            topScore[pos] = topScore[pos - 1];
                            topGx[pos] = topGx[pos - 1];
                            topGy[pos] = topGy[pos - 1];
                            pos--;
                        }
                        topScore[pos] = score;
                        topGx[pos] = gx;
                        topGy[pos] = gy;
                    }
                }
            }
        }

        float[] refGx = new float[peakCount];
        float[] refGy = new float[peakCount];
        float[] refNcc = new float[peakCount];
        float[] refMad = new float[peakCount];
        float[] refScore = {-9f, -9f, -9f, -9f};
        int top1Idx = -1;
        float top1Score = -9f;

        for (int k = 0; k < peakCount; k++) {
            if (topScore[k] <= -8f) continue;
            float bestS = -9f, bestN = -1f, bestM = 999f;
            float bGx = topGx[k], bGy = topGy[k];
            for (int dy = -3; dy <= 3; dy++) {
                float gy = clampFloat(topGy[k] + dy, 0f, og.height - 1f);
                for (int dx = -3; dx <= 3; dx++) {
                    float gx = clampFloat(topGx[k] + dx, 0f, og.width - 1f);
                    evalOuterRgb(og, gx, gy, sample, metrics);
                    float s = metrics[0] - metrics[1] / 120.0f;
                    if (s > bestS) {
                        bestS = s;
                        bestN = metrics[0];
                        bestM = metrics[1];
                        bGx = gx;
                        bGy = gy;
                    }
                }
            }
            refGx[k] = bGx;
            refGy[k] = bGy;
            refNcc[k] = bestN;
            refMad[k] = bestM;
            refScore[k] = bestS;
            if (bestS > top1Score) {
                top1Score = bestS;
                top1Idx = k;
            }
        }
        if (top1Idx < 0) return null;

        int chosen = top1Idx;
        if (lastX >= 0f && lastY >= 0f) {
            float bestDist = Float.POSITIVE_INFINITY;
            for (int k = 0; k < peakCount; k++) {
                if (refScore[k] >= top1Score - 0.04f && refNcc[k] >= minNcc && refMad[k] <= maxMad) {
                    float d = (float) Math.hypot(refGx[k] * og.scale - lastX, refGy[k] * og.scale - lastY);
                    if (d < bestDist) {
                        bestDist = d;
                        chosen = k;
                    }
                }
            }
        }
        if (refNcc[chosen] >= minNcc && refMad[chosen] <= maxMad) {
            float mx = refGx[chosen] * og.scale;
            float my = refGy[chosen] * og.scale;
            OuterArea area = restrictAreaId > 0 ? og.findAreaById(restrictAreaId) : og.findArea(mx, my);
            if (area == null) area = og.findArea(mx, my);
            float lx = area != null ? (mx - area.cropX0) : mx;
            float ly = area != null ? (my - area.cropY0) : my;
            float margin = (chosen == top1Idx && peakCount > 1 && refScore[1] > -8f)
                    ? (refScore[top1Idx] - refScore[1]) : 0f;
            return new OuterMatchResult(mx, my, lx, ly, refNcc[chosen], refMad[chosen],
                    area != null ? area.areaId : -1, true, margin);
        }
        return null;
    }

    /**
     * Real RGB template matching for full-screen outer island (3005) big map.
     * Replaces old blue-ocean color heuristic that falsely triggered on bag/loot screens.
     */
    OuterMatchResult matchOuterIslandBigMap(int[] argb, int w, int h) {
        OuterGrid og = this.outerGrid;
        if (og == null || argb == null || w <= h || h < 180) return null;
        float std = frameRgbStd(argb, w, h, Math.max(2, h / 120));
        if (std < 26.0f || std > 70.0f) return null;
        if (detectEggHeistModeHud(argb, w, h) || locateMinimap(argb, w, h) != null) return null;

        final int cols = 16;
        final int rows = 10;
        final int count = cols * rows;
        float x0 = 0.30f * w;
        float xSpan = 0.40f * w;
        float y0 = 0.24f * h;
        float ySpan = 0.52f * h;
        float[] raw = new float[count * 3];
        float[] oxBase = new float[count];
        float[] oyBase = new float[count];
        float cxScr = 0.5f * w;
        float cyScr = 0.5f * h;
        double cSum = 0.0, cSq = 0.0;
        int idx = 0;
        for (int r = 0; r < rows; r++) {
            float syF = y0 + ((r + 0.5f) / rows) * ySpan;
            int sy = clamp(Math.round(syF), 0, h - 1);
            int rowOff = sy * w;
            for (int c = 0; c < cols; c++) {
                float sxF = x0 + ((c + 0.5f) / cols) * xSpan;
                int sx = clamp(Math.round(sxF), 0, w - 1);
                int px = argb[rowOff + sx];
                int k = idx * 3;
                int rr = (px >> 16) & 0xff;
                int gg = (px >> 8) & 0xff;
                int bb = px & 0xff;
                raw[k] = rr;
                raw[k + 1] = gg;
                raw[k + 2] = bb;
                cSum += rr + gg + bb;
                cSq += rr * rr + gg * gg + bb * bb;
                oxBase[idx] = sxF - cxScr;
                oyBase[idx] = syF - cyScr;
                idx++;
            }
        }
        double cMean = cSum / (count * 3.0);
        double centerStd = Math.sqrt(Math.max(0.0, cSq / (count * 3.0) - cMean * cMean));
        if (centerStd < 24.0) return null;
        if (matchBigMap(argb, w, h) != null) return null;
        float[] ox = new float[count];
        float[] oy = new float[count];
        float[] metrics = new float[2];
        float[] mults = {0.88f, 1.0f, 1.15f};

        OuterMatchResult best = null;
        float bestScore = -9f;

        for (float mult : mults) {
            float invScale = (OUTER_BIGMAP_SCALE_DIVISOR * mult) / (h * og.scale);
            for (int i = 0; i < count; i++) {
                ox[i] = oxBase[i] * invScale;
                oy[i] = oyBase[i] * invScale;
            }
            RgbSample sample = buildRgbSample(raw, ox, oy, count);
            if (sample == null) continue;

            final int peakCount = 3;
            final float minSepSq = 18f * 18f;
            float[] topScore = {-9f, -9f, -9f};
            float[] topGx = new float[peakCount];
            float[] topGy = new float[peakCount];
            for (OuterArea a : og.areas) {
                for (int gy = a.minGy; gy <= a.maxGy; gy += 6) {
                    for (int gx = a.minGx; gx <= a.maxGx; gx += 6) {
                        evalOuterRgb(og, gx, gy, sample, metrics);
                        if (metrics[0] < 0.40f || metrics[1] > 42f) continue;
                        float s = metrics[0] - metrics[1] / 120.0f;
                        int near = -1;
                        for (int k = 0; k < peakCount; k++) {
                            if (topScore[k] > -8f) {
                                float dx = gx - topGx[k], dy = gy - topGy[k];
                                if (dx * dx + dy * dy < minSepSq) {
                                    near = k;
                                    break;
                                }
                            }
                        }
                        if (near >= 0) {
                            if (s > topScore[near]) {
                                topScore[near] = s;
                                topGx[near] = gx;
                                topGy[near] = gy;
                            }
                        } else if (s > topScore[peakCount - 1]) {
                            int pos = peakCount - 1;
                            while (pos > 0 && s > topScore[pos - 1]) {
                                topScore[pos] = topScore[pos - 1];
                                topGx[pos] = topGx[pos - 1];
                                topGy[pos] = topGy[pos - 1];
                                pos--;
                            }
                            topScore[pos] = s;
                            topGx[pos] = gx;
                            topGy[pos] = gy;
                        }
                    }
                }
            }
            for (int k = 0; k < peakCount; k++) {
                if (topScore[k] <= -8f) continue;
                float bGx = topGx[k], bGy = topGy[k], bS = -9f, bN = -1f, bM = 999f;
                for (int dy = -4; dy <= 4; dy += 2) {
                    float gy = clampFloat(topGy[k] + dy, 0f, og.height - 1f);
                    for (int dx = -4; dx <= 4; dx += 2) {
                        float gx = clampFloat(topGx[k] + dx, 0f, og.width - 1f);
                        evalOuterRgb(og, gx, gy, sample, metrics);
                        float s = metrics[0] - metrics[1] / 120.0f;
                        if (s > bS) {
                            bS = s; bN = metrics[0]; bM = metrics[1]; bGx = gx; bGy = gy;
                        }
                    }
                }
                float rGx = bGx, rGy = bGy;
                for (int dy = -2; dy <= 2; dy++) {
                    float gy = clampFloat(rGy + dy, 0f, og.height - 1f);
                    for (int dx = -2; dx <= 2; dx++) {
                        float gx = clampFloat(rGx + dx, 0f, og.width - 1f);
                        evalOuterRgb(og, gx, gy, sample, metrics);
                        float s = metrics[0] - metrics[1] / 120.0f;
                        if (s > bS) {
                            bS = s; bN = metrics[0]; bM = metrics[1]; bGx = gx; bGy = gy;
                        }
                    }
                }
                if (bN >= 0.68f && bM <= 24.0f && bS > bestScore) {
                    bestScore = bS;
                    float mx = bGx * og.scale;
                    float my = bGy * og.scale;
                    OuterArea area = og.findArea(mx, my);
                    float lx = area != null ? (mx - area.cropX0) : mx;
                    float ly = area != null ? (my - area.cropY0) : my;
                    best = new OuterMatchResult(mx, my, lx, ly, bN, bM, area != null ? area.areaId : -1, true);
                }
            }
        }
        if (best != null) return best;
        return matchZoomedOutOuterBigMap(og, argb, w, h);
    }

    private static final class DoorBlob {
        final float cx;
        final float cy;
        final int count;

        DoorBlob(float cx, float cy, int count) {
            this.cx = cx;
            this.cy = cy;
            this.count = count;
        }
    }

    private static List<DoorBlob> findDoorBlobs(int[] argb, int w, int h,
                                                int x0, int y0, int x1, int y1,
                                                int cell, int minPx, boolean blue) {
        int roiW = x1 - x0;
        int roiH = y1 - y0;
        int cw = roiW / cell;
        int ch = roiH / cell;
        if (cw < 2 || ch < 2) return new ArrayList<>();
        int[] bins = new int[cw * ch];
        for (int y = y0; y < y0 + ch * cell; y++) {
            int rowOff = y * w;
            int by = (y - y0) / cell;
            int binRow = by * cw;
            for (int x = x0; x < x0 + cw * cell; x++) {
                int px = argb[rowOff + x];
                int rr = (px >> 16) & 0xff;
                int gg = (px >> 8) & 0xff;
                int bb = px & 0xff;
                boolean hit = blue
                        ? (bb >= 185 && bb - rr >= 55 && gg >= 100 && gg <= 235)
                        : (rr >= 195 && gg >= 105 && gg <= 200 && bb <= 125 && rr - gg >= 25 && gg - bb >= 20);
                if (hit) {
                    bins[binRow + (x - x0) / cell]++;
                }
            }
        }
        int activeCount = 0;
        for (int v : bins) {
            if (v >= 2) activeCount++;
        }
        if (activeCount == 0) return new ArrayList<>();
        int[] acX = new int[activeCount];
        int[] acY = new int[activeCount];
        int ai = 0;
        for (int by = 0; by < ch; by++) {
            int binRow = by * cw;
            for (int bx = 0; bx < cw; bx++) {
                if (bins[binRow + bx] >= 2) {
                    acX[ai] = bx;
                    acY[ai] = by;
                    ai++;
                }
            }
        }
        boolean[] used = new boolean[activeCount];
        int[] queue = new int[activeCount];
        float maxSpan = 0.12f * h;
        List<DoorBlob> blobs = new ArrayList<>();
        for (int i = 0; i < activeCount; i++) {
            if (used[i]) continue;
            int qh = 0, qt = 0;
            queue[qt++] = i;
            used[i] = true;
            int minBx = acX[i], maxBx = acX[i], minBy = acY[i], maxBy = acY[i];
            while (qh < qt) {
                int u = queue[qh++];
                int ux = acX[u], uy = acY[u];
                if (ux < minBx) minBx = ux;
                if (ux > maxBx) maxBx = ux;
                if (uy < minBy) minBy = uy;
                if (uy > maxBy) maxBy = uy;
                for (int j = 0; j < activeCount; j++) {
                    if (!used[j] && Math.abs(acX[j] - ux) + Math.abs(acY[j] - uy) <= 2) {
                        used[j] = true;
                        queue[qt++] = j;
                    }
                }
            }
            int px0 = x0 + minBx * cell;
            int py0 = y0 + minBy * cell;
            int px1 = Math.min(x1, x0 + (maxBx + 1) * cell);
            int py1 = Math.min(y1, y0 + (maxBy + 1) * cell);
            int bw = px1 - px0;
            int bh = py1 - py0;
            if (bw > maxSpan || bh > maxSpan) continue;
            int count = 0;
            double sumX = 0.0, sumY = 0.0;
            for (int y = py0; y < py1; y++) {
                int rowOff = y * w;
                for (int x = px0; x < px1; x++) {
                    int px = argb[rowOff + x];
                    int rr = (px >> 16) & 0xff;
                    int gg = (px >> 8) & 0xff;
                    int bb = px & 0xff;
                    boolean hit = blue
                            ? (bb >= 185 && bb - rr >= 55 && gg >= 100 && gg <= 235)
                            : (rr >= 195 && gg >= 105 && gg <= 200 && bb <= 125 && rr - gg >= 25 && gg - bb >= 20);
                    if (hit) {
                        count++;
                        sumX += x;
                        sumY += y;
                    }
                }
            }
            if (count >= minPx) {
                blobs.add(new DoorBlob((float) (sumX / count), (float) (sumY / count), count));
            }
        }
        blobs.sort((a, b) -> Integer.compare(b.count, a.count));
        if (blobs.size() > 6) {
            return blobs.subList(0, 6);
        }
        return blobs;
    }

    /**
     * Zoomed-out outer island big-map fallback: detects the gold front-door and blue back-door
     * icon blobs against dark exploration fog, matches the unique door-pair vector across the
     * 5 outer islands, and verifies with per-channel zero-mean RGB NCC + luminance NCC.
     */
    private static OuterMatchResult matchZoomedOutOuterBigMap(OuterGrid og, int[] argb, int w, int h) {
        final int zCols = 28;
        final int zRows = 16;
        final int zTotal = zCols * zRows;
        float zx0 = 0.14f * w;
        float zxSpan = 0.80f * w;
        float zy0 = 0.10f * h;
        float zySpan = 0.82f * h;
        int fogCount = 0;
        for (int r = 0; r < zRows; r++) {
            int sy = clamp(Math.round(zy0 + ((r + 0.5f) / zRows) * zySpan), 0, h - 1);
            int rowOff = sy * w;
            for (int c = 0; c < zCols; c++) {
                int sx = clamp(Math.round(zx0 + ((c + 0.5f) / zCols) * zxSpan), 0, w - 1);
                int px = argb[rowOff + sx];
                int rr = (px >> 16) & 0xff;
                int gg = (px >> 8) & 0xff;
                int bb = px & 0xff;
                if (bb >= rr + 4 && rr >= 35 && rr <= 105 && bb >= 55 && bb <= 130) {
                    fogCount++;
                }
            }
        }
        if (fogCount / (float) zTotal < 0.35f) return null;

        int x0 = clamp(Math.round(0.12f * w), 0, w - 1);
        int x1 = clamp(Math.round(0.92f * w), 0, w);
        int y0 = clamp(Math.round(0.12f * h), 0, h - 1);
        int y1 = clamp(Math.round(0.90f * h), 0, h);
        int cell = Math.max(3, h / 115);
        int minPx = Math.max(12, Math.round((h / 465f) * (h / 465f) * 16f));

        List<DoorBlob> blueBlobs = findDoorBlobs(argb, w, h, x0, y0, x1, y1, cell, minPx, true);
        if (blueBlobs.isEmpty()) return null;
        List<DoorBlob> goldBlobs = findDoorBlobs(argb, w, h, x0, y0, x1, y1, cell, minPx, false);
        if (goldBlobs.isEmpty()) return null;

        final double maxAngErr = Math.toRadians(14.0);
        final float minDistS = 0.08f * h;
        final float maxDistS = 0.70f * w;
        final float skipDoorRad = 0.045f * h;
        final int gCols = 12;
        final int gRows = 10;
        final int maxSamples = gCols * gRows;
        float[] sR = new float[maxSamples];
        float[] sG = new float[maxSamples];
        float[] sB = new float[maxSamples];
        float[] mR = new float[maxSamples];
        float[] mG = new float[maxSamples];
        float[] mB = new float[maxSamples];

        OuterArea bestArea = null;
        float bestScore = -9f, bestPcNcc = -1f, bestCMad = 999f;
        float bestBxS = 0f, bestByS = 0f, bestInv = 1f;

        for (DoorBlob g : goldBlobs) {
            for (DoorBlob b : blueBlobs) {
                float dxS = g.cx - b.cx;
                float dyS = g.cy - b.cy;
                float distS = (float) Math.hypot(dxS, dyS);
                if (distS < minDistS || distS > maxDistS) continue;
                double angS = Math.atan2(dyS, dxS);
                for (OuterArea a : og.areas) {
                    if ((a.entGx == 0 && a.entGy == 0) || (a.extGx == 0 && a.extGy == 0)) continue;
                    float dxG = a.entGx - a.extGx;
                    float dyG = a.entGy - a.extGy;
                    float distG = (float) Math.hypot(dxG, dyG);
                    if (distG < 1f) continue;
                    double angG = Math.atan2(dyG, dxG);
                    double angErr = Math.abs(Math.atan2(Math.sin(angS - angG), Math.cos(angS - angG)));
                    if (angErr > maxAngErr) continue;
                    float inv = distG / distS;
                    float divisor = inv * h * og.scale;
                    if (divisor < 900f || divisor > 3200f) continue;

                    int gxStart = a.minGx + 20;
                    int gxEnd = a.maxGx - 20;
                    int gyStart = a.minGy + 20;
                    int gyEnd = a.maxGy - 20;
                    if (gxEnd <= gxStart || gyEnd <= gyStart) continue;

                    int n = 0;
                    double sumSR = 0.0, sumSG = 0.0, sumSB = 0.0;
                    double sumMR = 0.0, sumMG = 0.0, sumMB = 0.0;
                    for (int r = 0; r < gRows; r++) {
                        float gyI = gyStart + (r / (float) (gRows - 1)) * (gyEnd - gyStart);
                        int gyInt = clamp(Math.round(gyI), 0, og.height - 1);
                        float sy = b.cy + (gyI - a.extGy) / inv;
                        if (sy < 0.08f * h || sy >= 0.94f * h) continue;
                        int syInt = clamp(Math.round(sy), 0, h - 1);
                        int rowOff = syInt * w;
                        for (int c = 0; c < gCols; c++) {
                            float gxI = gxStart + (c / (float) (gCols - 1)) * (gxEnd - gxStart);
                            float sx = b.cx + (gxI - a.extGx) / inv;
                            if (sx < 0.08f * w || sx >= 0.96f * w) continue;
                            if (Math.hypot(sx - b.cx, sy - b.cy) < skipDoorRad
                                    || Math.hypot(sx - g.cx, sy - g.cy) < skipDoorRad) {
                                continue;
                            }
                            int sxInt = clamp(Math.round(sx), 0, w - 1);
                            int px = argb[rowOff + sxInt];
                            int sr = (px >> 16) & 0xff;
                            int sg = (px >> 8) & 0xff;
                            int sb = px & 0xff;
                            if (Math.abs(sr - 67) + Math.abs(sg - 76) + Math.abs(sb - 96) < 28) continue;
                            int gxInt = clamp(Math.round(gxI), 0, og.width - 1);
                            int off = (gyInt * og.width + gxInt) * 3;
                            int mr = og.rgb[off] & 0xff;
                            int mg = og.rgb[off + 1] & 0xff;
                            int mb = og.rgb[off + 2] & 0xff;
                            sR[n] = sr; sG[n] = sg; sB[n] = sb;
                            mR[n] = mr; mG[n] = mg; mB[n] = mb;
                            sumSR += sr; sumSG += sg; sumSB += sb;
                            sumMR += mr; sumMG += mg; sumMB += mb;
                            n++;
                        }
                    }
                    if (n < 32) continue;

                    float meanSR = (float) (sumSR / n), meanSG = (float) (sumSG / n), meanSB = (float) (sumSB / n);
                    float meanMR = (float) (sumMR / n), meanMG = (float) (sumMG / n), meanMB = (float) (sumMB / n);
                    double dot = 0.0, sSq = 0.0, mSq = 0.0, cMadSum = 0.0;
                    double lDot = 0.0, slSq = 0.0, mlSq = 0.0;
                    for (int i = 0; i < n; i++) {
                        float dsr = sR[i] - meanSR, dsg = sG[i] - meanSG, dsb = sB[i] - meanSB;
                        float dmr = mR[i] - meanMR, dmg = mG[i] - meanMG, dmb = mB[i] - meanMB;
                        dot += dsr * dmr + dsg * dmg + dsb * dmb;
                        sSq += dsr * dsr + dsg * dsg + dsb * dsb;
                        mSq += dmr * dmr + dmg * dmg + dmb * dmb;
                        cMadSum += Math.abs(dsr - dmr) + Math.abs(dsg - dmg) + Math.abs(dsb - dmb);
                        float dsl = 0.299f * dsr + 0.587f * dsg + 0.114f * dsb;
                        float dml = 0.299f * dmr + 0.587f * dmg + 0.114f * dmb;
                        lDot += dsl * dml;
                        slSq += dsl * dsl;
                        mlSq += dml * dml;
                    }
                    if (sSq <= 100.0 || mSq <= 100.0 || slSq <= 25.0 || mlSq <= 25.0) continue;
                    float pcNcc = (float) (dot / Math.sqrt(sSq * mSq));
                    float lumNcc = (float) (lDot / Math.sqrt(slSq * mlSq));
                    if (pcNcc < 0.45f || lumNcc < 0.45f) continue;
                    float cMad = (float) (cMadSum / (n * 3.0));
                    float score = pcNcc - 0.5f * (float) angErr;
                    if (score > bestScore) {
                        bestScore = score;
                        bestPcNcc = pcNcc;
                        bestCMad = cMad;
                        bestArea = a;
                        bestBxS = b.cx;
                        bestByS = b.cy;
                        bestInv = inv;
                    }
                }
            }
        }
        if (bestArea == null) return null;

        float cGx = bestArea.extGx + (0.5f * w - bestBxS) * bestInv;
        float cGy = bestArea.extGy + (0.5f * h - bestByS) * bestInv;
        if (cGx < bestArea.minGx || cGx > bestArea.maxGx || cGy < bestArea.minGy || cGy > bestArea.maxGy) {
            cGx = 0.5f * (bestArea.entGx + bestArea.extGx);
            cGy = 0.5f * (bestArea.entGy + bestArea.extGy);
        }
        float mx = cGx * og.scale;
        float my = cGy * og.scale;
        return new OuterMatchResult(mx, my, mx - bestArea.cropX0, my - bestArea.cropY0,
                bestPcNcc, bestCMad, bestArea.areaId, true);
    }

    boolean isFloor(int mapId, float mapX, float mapY) {
        MapGrid mg = byId.get(mapId);
        if (mg == null) return false;
        int ix = clamp(Math.round(mapX / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int iy = clamp(Math.round(mapY / GRID_TO_MAP), 0, GRID_SIZE - 1);
        return (mg.lum512[iy * GRID_SIZE + ix] & 0xff) >= FLOOR_BFS_THRESH;
    }

    static MinimapPatch sampleMinimapPatch(int[] argb, int w, int h, float cx, float cy) {
        if (argb == null || w <= h || h < 180) return null;
        float scMini = h / MINIMAP_SCALE_DIVISOR;
        float stepPx = scMini * GRID_TO_MAP;
        if (stepPx <= 0.05f) return null;
        int sz = MinimapPatch.SIZE;
        int rad = MinimapPatch.RAD;
        float[] lum = new float[sz * sz];
        for (int gy = -rad; gy <= rad; gy++) {
            int sy = Math.round(cy + gy * stepPx);
            int dstRow = (gy + rad) * sz;
            if (sy < 0 || sy >= h) {
                Arrays.fill(lum, dstRow, dstRow + sz, Float.NaN);
                continue;
            }
            int srcRow = sy * w;
            for (int gx = -rad; gx <= rad; gx++) {
                int sx = Math.round(cx + gx * stepPx);
                if (sx < 0 || sx >= w) {
                    lum[dstRow + gx + rad] = Float.NaN;
                } else {
                    int px = argb[srcRow + sx];
                    int r = (px >> 16) & 0xff;
                    int g = (px >> 8) & 0xff;
                    int b = px & 0xff;
                    lum[dstRow + gx + rad] = 0.299f * r + 0.587f * g + 0.114f * b;
                }
            }
        }
        return new MinimapPatch(lum);
    }

    private static float evalOdomNcc(float[] prev, float[] curr, int dxG, int dyG, int sampleStep, int[] outPairs) {
        final int rad = MinimapPatch.RAD;
        final int sz = MinimapPatch.SIZE;
        final int rMinSq = 9 * 9;
        final int rMaxSq = 26 * 26;
        double sP = 0.0, sC = 0.0, sPP = 0.0, sCC = 0.0, sPC = 0.0;
        int n = 0;
        for (int v = -26; v <= 26; v += sampleStep) {
            int pv = v + dyG;
            int pv2 = pv * pv;
            if (pv < -26 || pv > 26) continue;
            int v2 = v * v;
            int cRow = (v + rad) * sz;
            int pRow = (pv + rad) * sz;
            for (int u = -26; u <= 26; u += sampleStep) {
                int r2c = u * u + v2;
                if (r2c <= rMinSq || r2c > rMaxSq) continue;
                int pu = u + dxG;
                if (pu < -26 || pu > 26) continue;
                int r2p = pu * pu + pv2;
                if (r2p <= rMinSq || r2p > rMaxSq) continue;
                float cp = curr[cRow + u + rad];
                float pp = prev[pRow + pu + rad];
                if (Float.isNaN(cp) || Float.isNaN(pp)) continue;
                sC += cp;
                sP += pp;
                sCC += cp * cp;
                sPP += pp * pp;
                sPC += pp * cp;
                n++;
            }
        }
        outPairs[0] = n;
        if (n < 32) return -1f;
        double varC = sCC - (sC * sC) / n;
        double varP = sPP - (sP * sP) / n;
        double denom = Math.sqrt(Math.max(0.0, varC) * Math.max(0.0, varP));
        if (denom < 1e-2) return -1f;
        return (float) ((sPC - (sP * sC) / n) / denom);
    }

    /**
     * Estimate player displacement between two consecutive North-Up minimap frames.
     * Sign convention: walking (+dx, +dy) shifts minimap terrain by (-dx, -dy),
     * so curr[u, v] correlates with prev[u + dx, v + dy].
     */
    static OdomResult estimateMinimapDisplacement(MinimapPatch prev, MinimapPatch curr) {
        if (prev == null || curr == null || prev.lum == null || curr.lum == null) return null;
        int[] pairs = new int[1];
        float bestNcc = -1f;
        int bestDx = 0, bestDy = 0;
        for (int dyG = -14; dyG <= 14; dyG += 2) {
            for (int dxG = -14; dxG <= 14; dxG += 2) {
                float ncc = evalOdomNcc(prev.lum, curr.lum, dxG, dyG, 2, pairs);
                if (ncc > bestNcc) {
                    bestNcc = ncc;
                    bestDx = dxG;
                    bestDy = dyG;
                }
            }
        }
        if (bestNcc <= -1f) return null;
        int cDx = bestDx, cDy = bestDy;
        bestNcc = -1f;
        int bestPairs = 0;
        for (int dyG = cDy - 2; dyG <= cDy + 2; dyG++) {
            for (int dxG = cDx - 2; dxG <= cDx + 2; dxG++) {
                float ncc = evalOdomNcc(prev.lum, curr.lum, dxG, dyG, 1, pairs);
                if (ncc > bestNcc) {
                    bestNcc = ncc;
                    bestDx = dxG;
                    bestDy = dyG;
                    bestPairs = pairs[0];
                }
            }
        }
        if (bestNcc <= -1f) return null;
        return new OdomResult(bestDx * GRID_TO_MAP, bestDy * GRID_TO_MAP, bestNcc, bestPairs);
    }

    /**
     * Pure local tracking strictly restricted to floor cells reachable from (anchorMapX, anchorMapY)
     * via leak-proof 8-neighbor BFS within maxWalkPx. Never jumps across walls or teleports globally.
     */
    TrackResult trackMinimapConnected(int mapId, int[] argb, int w, int h, float cx, float cy,
                                      float anchorMapX, float anchorMapY,
                                      float predMapX, float predMapY,
                                      boolean hasPred, float maxWalkPx) {
        MapGrid mg = byId.get(mapId);
        if (mg == null) return null;
        RingSample ring = sampleMinimapRing(argb, w, h, cx, cy);
        if (ring == null) return null;

        int startGx = clamp(Math.round(anchorMapX / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int startGy = clamp(Math.round(anchorMapY / GRID_TO_MAP), 0, GRID_SIZE - 1);
        if ((mg.lum512[startGy * GRID_SIZE + startGx] & 0xff) < FLOOR_BFS_THRESH) {
            int snapX = startGx, snapY = startGy;
            int bestD2 = Integer.MAX_VALUE;
            for (int oy = -4; oy <= 4; oy++) {
                int ny = startGy + oy;
                if (ny < 0 || ny >= GRID_SIZE) continue;
                int rowOff = ny * GRID_SIZE;
                for (int ox = -4; ox <= 4; ox++) {
                    int nx = startGx + ox;
                    if (nx < 0 || nx >= GRID_SIZE) continue;
                    if ((mg.lum512[rowOff + nx] & 0xff) >= FLOOR_BFS_THRESH) {
                        int d2 = ox * ox + oy * oy;
                        if (d2 < bestD2) {
                            bestD2 = d2;
                            snapX = nx;
                            snapY = ny;
                        }
                    }
                }
            }
            if (bestD2 == Integer.MAX_VALUE) return null;
            startGx = snapX;
            startGy = snapY;
        }

        int maxWalkG = clamp(Math.round(maxWalkPx / GRID_TO_MAP), 10, 200);
        int minX = Math.max(0, startGx - maxWalkG);
        int maxX = Math.min(GRID_SIZE - 1, startGx + maxWalkG);
        int minY = Math.max(0, startGy - maxWalkG);
        int maxY = Math.min(GRID_SIZE - 1, startGy + maxWalkG);
        int bw = maxX - minX + 1;
        int bh = maxY - minY + 1;

        short[] dist = new short[bw * bh];
        Arrays.fill(dist, (short) -1);
        int[] queue = new int[bw * bh];
        int head = 0, tail = 0;

        int sIdx = (startGy - minY) * bw + (startGx - minX);
        dist[sIdx] = 0;
        queue[tail++] = sIdx;

        final int[] dxs = {1, -1, 0, 0, 1, 1, -1, -1};
        final int[] dys = {0, 0, 1, -1, 1, -1, 1, -1};
        while (head < tail) {
            int cur = queue[head++];
            short cd = dist[cur];
            if (cd >= maxWalkG) continue;
            int lx = cur % bw;
            int ly = cur / bw;
            int gx = minX + lx;
            int gy = minY + ly;
            for (int k = 0; k < 8; k++) {
                int dx = dxs[k], dy = dys[k];
                int nlx = lx + dx, nly = ly + dy;
                if (nlx < 0 || nlx >= bw || nly < 0 || nly >= bh) continue;
                int nIdx = nly * bw + nlx;
                if (dist[nIdx] >= 0) continue;
                int ngx = gx + dx, ngy = gy + dy;
                if ((mg.lum512[ngy * GRID_SIZE + ngx] & 0xff) < FLOOR_BFS_THRESH) continue;
                // Strictly prevent diagonal leaks through touching wall corners.
                if (k >= 4) {
                    if ((mg.lum512[gy * GRID_SIZE + ngx] & 0xff) < FLOOR_BFS_THRESH
                        || (mg.lum512[ngy * GRID_SIZE + gx] & 0xff) < FLOOR_BFS_THRESH) {
                        continue;
                    }
                }
                dist[nIdx] = (short) (cd + 1);
                queue[tail++] = nIdx;
            }
        }

        float walkDenom = Math.max(1f, maxWalkG);
        if (maxWalkG > 48) {
            // Wide floor-connected corridor recovery: keep top 3 spatially separated peaks
            // with gentle walk tie-break so exiting a long featureless corridor snaps cleanly
            // into the distinctive room ahead without ever crossing walls.
            final int peakCount = 3;
            final float minSepSq = 12f * 12f;
            float[] topScore = {-9f, -9f, -9f};
            int[] topGx = new int[peakCount];
            int[] topGy = new int[peakCount];

            for (int ly = 0; ly < bh; ly++) {
                int gy = minY + ly;
                if ((gy & 1) != 0) continue;
                int rowOff = ly * bw;
                for (int lx = 0; lx < bw; lx++) {
                    int gx = minX + lx;
                    if ((gx & 1) != 0) continue;
                    short cd = dist[rowOff + lx];
                    if (cd < 0) continue;
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    if (ncc <= 0f) continue;
                    float dWalk = cd / walkDenom;
                    float score = ncc - 0.025f * dWalk;

                    int nearIdx = -1;
                    for (int k = 0; k < peakCount; k++) {
                        if (topScore[k] > -8f) {
                            float dx = gx - topGx[k];
                            float dy = gy - topGy[k];
                            if (dx * dx + dy * dy < minSepSq) {
                                nearIdx = k;
                                break;
                            }
                        }
                    }
                    if (nearIdx >= 0) {
                        if (score > topScore[nearIdx]) {
                            topScore[nearIdx] = score;
                            topGx[nearIdx] = gx;
                            topGy[nearIdx] = gy;
                            while (nearIdx > 0 && topScore[nearIdx] > topScore[nearIdx - 1]) {
                                float ts = topScore[nearIdx - 1]; topScore[nearIdx - 1] = topScore[nearIdx]; topScore[nearIdx] = ts;
                                int tx = topGx[nearIdx - 1]; topGx[nearIdx - 1] = topGx[nearIdx]; topGx[nearIdx] = tx;
                                int ty = topGy[nearIdx - 1]; topGy[nearIdx - 1] = topGy[nearIdx]; topGy[nearIdx] = ty;
                                nearIdx--;
                            }
                        }
                    } else if (score > topScore[peakCount - 1]) {
                        int pos = peakCount - 1;
                        while (pos > 0 && score > topScore[pos - 1]) {
                            topScore[pos] = topScore[pos - 1];
                            topGx[pos] = topGx[pos - 1];
                            topGy[pos] = topGy[pos - 1];
                            pos--;
                        }
                        topScore[pos] = score;
                        topGx[pos] = gx;
                        topGy[pos] = gy;
                    }
                }
            }

            float[] refGx = new float[peakCount];
            float[] refGy = new float[peakCount];
            float[] refNcc = {-1f, -1f, -1f};
            float[] refScore = {-9f, -9f, -9f};
            int top1Idx = -1;
            float top1Score = -9f;

            for (int k = 0; k < peakCount; k++) {
                if (topScore[k] <= -8f) continue;
                float bScore = -9f, bNcc = -1f;
                int bGx = topGx[k], bGy = topGy[k];
                for (int oy = -2; oy <= 2; oy++) {
                    int gy = topGy[k] + oy;
                    if (gy < minY || gy > maxY) continue;
                    int rowOff = (gy - minY) * bw;
                    for (int ox = -2; ox <= 2; ox++) {
                        int gx = topGx[k] + ox;
                        if (gx < minX || gx > maxX) continue;
                        short cd = dist[rowOff + (gx - minX)];
                        if (cd < 0) continue;
                        float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                        float dWalk = cd / walkDenom;
                        float s = ncc - 0.025f * dWalk;
                        if (s > bScore) {
                            bScore = s;
                            bNcc = ncc;
                            bGx = gx;
                            bGy = gy;
                        }
                    }
                }
                refGx[k] = bGx;
                refGy[k] = bGy;
                refNcc[k] = bNcc;
                refScore[k] = bScore;
                if (bScore > top1Score) {
                    top1Score = bScore;
                    top1Idx = k;
                }
            }
            if (top1Idx < 0 || refNcc[top1Idx] <= -1f) return null;

            float top2Ncc = -1f;
            for (int k = 0; k < peakCount; k++) {
                if (k == top1Idx || refNcc[k] <= -1f) continue;
                float dx = refGx[k] - refGx[top1Idx];
                float dy = refGy[k] - refGy[top1Idx];
                if (dx * dx + dy * dy >= 10f * 10f && refNcc[k] > top2Ncc) {
                    top2Ncc = refNcc[k];
                }
            }
            float margin = top2Ncc > -1f ? (refNcc[top1Idx] - top2Ncc) : refNcc[top1Idx];
            return new TrackResult(refGx[top1Idx] * GRID_TO_MAP, refGy[top1Idx] * GRID_TO_MAP,
                    refNcc[top1Idx], false, margin);
        }

        float priorGx = hasPred ? (predMapX / GRID_TO_MAP) : startGx;
        float priorGy = hasPred ? (predMapY / GRID_TO_MAP) : startGy;
        float priorDenom = hasPred ? 10f : Math.max(8f, maxWalkG);

        float bestPen = -9f;
        float bestRawNcc = -1f;
        float bestGx = startGx;
        float bestGy = startGy;

        for (int ly = 0; ly < bh; ly++) {
            int gy = minY + ly;
            boolean evenY = (gy & 1) == 0;
            int rowOff = ly * bw;
            for (int lx = 0; lx < bw; lx++) {
                int gx = minX + lx;
                if (!evenY || (gx & 1) != 0) continue;
                short cd = dist[rowOff + lx];
                if (cd < 0) continue;
                float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                float dPrior = (float) Math.hypot(gx - priorGx, gy - priorGy) / priorDenom;
                float dWalk = cd / walkDenom;
                float pen = ncc - (hasPred ? 0.08f * Math.min(4f, dPrior * dPrior) : 0.06f * dWalk * dWalk)
                    - 0.04f * dWalk * dWalk;
                if (pen > bestPen) {
                    bestPen = pen;
                    bestRawNcc = ncc;
                    bestGx = gx;
                    bestGy = gy;
                }
            }
        }

        int pgx = Math.round(priorGx), pgy = Math.round(priorGy);
        if (pgx >= minX && pgx <= maxX && pgy >= minY && pgy <= maxY) {
            short cd = dist[(pgy - minY) * bw + (pgx - minX)];
            if (cd >= 0) {
                float ncc = evalRingNcc(mg.lum512, pgx, pgy, ring);
                float dPrior = (float) Math.hypot(pgx - priorGx, pgy - priorGy) / priorDenom;
                float dWalk = cd / walkDenom;
                float pen = ncc - (hasPred ? 0.08f * Math.min(4f, dPrior * dPrior) : 0.06f * dWalk * dWalk)
                    - 0.04f * dWalk * dWalk;
                if (pen > bestPen) {
                    bestPen = pen;
                    bestRawNcc = ncc;
                    bestGx = pgx;
                    bestGy = pgy;
                }
            }
        }

        int cGx = Math.round(bestGx), cGy = Math.round(bestGy);
        for (int oy = -2; oy <= 2; oy++) {
            int gy = cGy + oy;
            if (gy < minY || gy > maxY) continue;
            int rowOff = (gy - minY) * bw;
            for (int ox = -2; ox <= 2; ox++) {
                int gx = cGx + ox;
                if (gx < minX || gx > maxX) continue;
                short cd = dist[rowOff + (gx - minX)];
                if (cd < 0) continue;
                float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                float dPrior = (float) Math.hypot(gx - priorGx, gy - priorGy) / priorDenom;
                float dWalk = cd / walkDenom;
                float pen = ncc - (hasPred ? 0.08f * Math.min(4f, dPrior * dPrior) : 0.06f * dWalk * dWalk)
                    - 0.04f * dWalk * dWalk;
                if (pen > bestPen) {
                    bestPen = pen;
                    bestRawNcc = ncc;
                    bestGx = gx;
                    bestGy = gy;
                }
            }
        }
        if (bestRawNcc <= -1f) return null;
        return new TrackResult(bestGx * GRID_TO_MAP, bestGy * GRID_TO_MAP, bestRawNcc, false, 0f);
    }

    static float frameRgbStd(int[] argb, int w, int h, int strideStep) {
        int step = Math.max(1, strideStep);
        double sum = 0.0;
        double sumSq = 0.0;
        long n = 0;
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int px = argb[row + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                sum += r + g + b;
                sumSq += r * r + g * g + b * b;
                n += 3;
            }
        }
        if (n <= 0) return 0f;
        double mean = sum / n;
        double var = Math.max(0.0, sumSq / n - mean * mean);
        return (float) Math.sqrt(var);
    }

    /**
     * Match a full-screen dungeon big map (`地图` view).
     * Rejects gameplay screens and outer-island big maps cleanly.
     */
    BigMapResult matchBigMap(int[] argb, int w, int h) {
        return matchBigMap(argb, w, h, 0, 0, 0, 0);
    }

    /**
     * Match a full-screen dungeon big map while excluding our own expanded overlay rectangle
     * (in capture pixel coordinates) so the overlay never breaks std/fog/peak detection.
     */
    BigMapResult matchBigMap(int[] argb, int w, int h, int exX0, int exY0, int exX1, int exY1) {
        if (argb == null || w <= h || h < 180 || grids.isEmpty()) return null;

        int step = Math.max(1, Math.round(h / 360.0f));
        int w4 = w / step;
        int h4 = h / step;
        if (w4 < 160 || h4 < 120) return null;

        boolean hasExcl = exX1 > exX0 && exY1 > exY0;
        int ex4X0 = hasExcl ? clamp(exX0 / step, 0, w4) : 0;
        int ex4Y0 = hasExcl ? clamp(exY0 / step, 0, h4) : 0;
        int ex4X1 = hasExcl ? clamp((exX1 + step - 1) / step, 0, w4) : 0;
        int ex4Y1 = hasExcl ? clamp((exY1 + step - 1) / step, 0, h4) : 0;

        int n4 = w4 * h4;
        byte[] rr = new byte[n4];
        byte[] gg = new byte[n4];
        byte[] bb = new byte[n4];
        float[] lum4 = new float[n4];

        double sum = 0.0;
        double sumSq = 0.0;
        long statCount = 0;
        for (int y4 = 0; y4 < h4; y4++) {
            int sy = Math.min(h - 1, y4 * step);
            int srcRow = sy * w;
            int dstRow = y4 * w4;
            boolean inExclRow = hasExcl && y4 >= ex4Y0 && y4 < ex4Y1;
            for (int x4 = 0; x4 < w4; x4++) {
                int sx = Math.min(w - 1, x4 * step);
                int px = argb[srcRow + sx];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                int idx = dstRow + x4;
                rr[idx] = (byte) r;
                gg[idx] = (byte) g;
                bb[idx] = (byte) b;
                lum4[idx] = 0.299f * r + 0.587f * g + 0.114f * b;
                if (!(inExclRow && x4 >= ex4X0 && x4 < ex4X1)) {
                    sum += r + g + b;
                    sumSq += r * r + g * g + b * b;
                    statCount += 3;
                }
            }
        }
        if (statCount < 3000) return null;
        double mean = sum / statCount;
        double std = Math.sqrt(Math.max(0.0, sumSq / statCount - mean * mean));
        if (std >= 34.0) return null;

        int roiX0 = Math.round(w4 * 0.13f);
        int roiX1 = Math.round(w4 * 0.97f);
        int roiY0 = Math.round(h4 * 0.04f);
        int roiY1 = Math.round(h4 * 0.97f);
        int roiCount = 0;
        int fogCount = 0;

        byte[] goldMask = new byte[n4];
        byte[] yelMask = new byte[n4];
        byte[] blueMask = new byte[n4];

        for (int y = roiY0; y < roiY1; y++) {
            int row = y * w4;
            boolean inExclRow = hasExcl && y >= ex4Y0 && y < ex4Y1;
            for (int x = roiX0; x < roiX1; x++) {
                if (inExclRow && x >= ex4X0 && x < ex4X1) continue;
                int idx = row + x;
                int r = rr[idx] & 0xff;
                int g = gg[idx] & 0xff;
                int b = bb[idx] & 0xff;
                roiCount++;
                if (b >= r + 4 && r >= 35 && r <= 115 && b >= 60 && b <= 145) {
                    fogCount++;
                }
                if (r > 175 && g > 100 && g < 215 && (r - b) > 55 && (r - g) > 15) {
                    goldMask[idx] = 1;
                }
                if (r > 215 && g > 195 && b < 130 && (r - b) > 110) {
                    yelMask[idx] = 1;
                }
                if (b > 170 && (b - r) > 32 && g > 110) {
                    blueMask[idx] = 1;
                }
            }
        }
        if (roiCount == 0 || (fogCount / (float) roiCount) < 0.65f) {
            return null;
        }

        int cell = Math.max(6, Math.round(h4 / 36.0f));
        float sizeScale = h4 / 360.0f;
        int maxBlob = Math.round(220 * sizeScale * sizeScale);
        int minPx = Math.max(3, Math.round(4 * sizeScale * sizeScale));

        List<Peak> goldPeaks = findGridPeaks(goldMask, w4, h4, cell, minPx, maxBlob, 8);
        List<Peak> yelPeaks = findGridPeaks(yelMask, w4, h4, cell, minPx, maxBlob, 3);
        List<Peak> bluePeaks = findGridPeaks(blueMask, w4, h4, cell, minPx, maxBlob, 6);

        List<Peak> entCands = new ArrayList<>(goldPeaks.size() + yelPeaks.size());
        entCands.addAll(goldPeaks);
        entCands.addAll(yelPeaks);
        if (entCands.isEmpty()) return null;

        // Build ring sampling offsets scaled to h4 (matches [-30..30] step 2 at h4=360).
        int ringMax = Math.max(12, Math.round(30 * sizeScale));
        int ringMin = Math.max(4, Math.round(9 * sizeScale));
        int ringStep = Math.max(1, Math.round(2 * sizeScale));
        int ringMinSq = ringMin * ringMin;
        int ringMaxSq = ringMax * ringMax;
        int maxRingPts = ((2 * ringMax / ringStep + 1) * (2 * ringMax / ringStep + 1));
        int[] rdx = new int[maxRingPts];
        int[] rdy = new int[maxRingPts];
        int ringCount = 0;
        for (int dy = -ringMax; dy <= ringMax; dy += ringStep) {
            for (int dx = -ringMax; dx <= ringMax; dx += ringStep) {
                int d2 = dx * dx + dy * dy;
                if (d2 >= ringMinSq && d2 <= ringMaxSq) {
                    rdx[ringCount] = dx;
                    rdy[ringCount] = dy;
                    ringCount++;
                }
            }
        }
        float[] sv = new float[ringCount];
        float[] mv = new float[ringCount];

        float scale4Nom = h4 / BIG_MAP_SCALE_DIVISOR;
        float minDist = 18f * sizeScale;
        int shift = Math.max(1, Math.round(2 * sizeScale));

        BigMapResult best = null;
        float secondScore = -9f;

        for (MapGrid mg : grids) {
            float exG = mg.entranceX / GRID_TO_MAP;
            float eyG = mg.entranceY / GRID_TO_MAP;
            float mdx = mg.exitX - mg.entranceX;
            float mdy = mg.exitY - mg.entranceY;
            float mdist = (float) Math.hypot(mdx, mdy);
            double mang = Math.atan2(mdy, mdx);

            float bestTotal = -9f;
            float bestNcc = -1f;
            boolean bestHasExit = false;

            for (Peak ent : entCands) {
                boolean matchedExit = false;
                float bestAng = 99f;
                float useScale = scale4Nom;
                if (mdist > 1f) {
                    for (Peak bx : bluePeaks) {
                        float sdx = bx.x - ent.x;
                        float sdy = bx.y - ent.y;
                        float sdist = (float) Math.hypot(sdx, sdy);
                        if (sdist < minDist) continue;
                        double sang = Math.atan2(sdy, sdx);
                        double diff = Math.atan2(Math.sin(sang - mang), Math.cos(sang - mang));
                        float angDeg = (float) Math.toDegrees(Math.abs(diff));
                        float estScale = sdist / mdist;
                        if (angDeg < 5.5f && estScale >= 0.88f * scale4Nom && estScale <= 1.15f * scale4Nom) {
                            if (angDeg < bestAng) {
                                matchedExit = true;
                                bestAng = angDeg;
                                useScale = estScale;
                            }
                        }
                    }
                }
                float ratioG = 1.0f / (GRID_TO_MAP * useScale);
                float maxNcc = -1f;
                for (int syOff = -shift; syOff <= shift; syOff += shift) {
                    for (int sxOff = -shift; sxOff <= shift; sxOff += shift) {
                        double sMean = 0.0;
                        double mMean = 0.0;
                        for (int i = 0; i < ringCount; i++) {
                            int sxi = clamp(Math.round(ent.x + sxOff + rdx[i]), 0, w4 - 1);
                            int syi = clamp(Math.round(ent.y + syOff + rdy[i]), 0, h4 - 1);
                            int mxi = clamp(Math.round(exG + rdx[i] * ratioG), 0, GRID_SIZE - 1);
                            int myi = clamp(Math.round(eyG + rdy[i] * ratioG), 0, GRID_SIZE - 1);
                            float sVal = lum4[syi * w4 + sxi];
                            float mVal = mg.lum512[myi * GRID_SIZE + mxi] & 0xff;
                            sv[i] = sVal;
                            mv[i] = mVal;
                            sMean += sVal;
                            mMean += mVal;
                        }
                        float ncc = computeNcc(sv, mv, ringCount, (float) (sMean / ringCount), (float) (mMean / ringCount));
                        if (ncc > maxNcc) maxNcc = ncc;
                    }
                }
                float total = maxNcc + (matchedExit ? (0.30f - 0.03f * bestAng) : 0.0f);
                if (total > bestTotal) {
                    bestTotal = total;
                    bestNcc = maxNcc;
                    bestHasExit = matchedExit;
                }
            }

            if (best == null || bestTotal > best.score) {
                if (best != null) secondScore = best.score;
                best = new BigMapResult(mg.mapId, bestTotal, bestNcc, bestHasExit);
            } else if (bestTotal > secondScore) {
                secondScore = bestTotal;
            }
        }

        if (best != null && best.score >= 0.72f && (best.score - secondScore) >= 0.08f) {
            return best;
        }
        return null;
    }

    /**
     * Identifies the Egg Heist / Open-World bag & loot search screen:
     * pastel lavender gap + top band plus large neutral light-grey item card(s).
     */
    boolean detectBagOrLootScreen(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return false;
        int gapTot = 0, gapHit = 0;
        int gy0 = clamp(Math.round(0.12f * h), 0, h - 1);
        int gy1 = clamp(Math.round(0.88f * h), gy0 + 1, h);
        int gx0 = clamp(Math.round(0.46f * w), 0, w - 1);
        int gx1 = clamp(Math.round(0.60f * w), gx0 + 1, w);
        for (int y = gy0; y < gy1; y += 4) {
            int rowOff = y * w;
            for (int x = gx0; x < gx1; x += 4) {
                int px = argb[rowOff + x];
                int r = (px >> 16) & 0xff;
                int b = px & 0xff;
                gapTot++;
                if (b > r + 12 && r > 135 && b > 180) gapHit++;
            }
        }
        float gapLav = gapTot > 0 ? (gapHit / (float) gapTot) : 0f;
        if (gapLav < 0.45f) return false;

        int topTot = 0, topHit = 0;
        int ty0 = clamp(Math.round(0.01f * h), 0, h - 1);
        int ty1 = clamp(Math.round(0.09f * h), ty0 + 1, h);
        int tx0 = clamp(Math.round(0.45f * w), 0, w - 1);
        int tx1 = clamp(Math.round(0.95f * w), tx0 + 1, w);
        for (int y = ty0; y < ty1; y += 2) {
            int rowOff = y * w;
            for (int x = tx0; x < tx1; x += 4) {
                int px = argb[rowOff + x];
                int r = (px >> 16) & 0xff;
                int b = px & 0xff;
                topTot++;
                if (b > r + 10 && r > 125 && b > 170) topHit++;
            }
        }
        float topLav = topTot > 0 ? (topHit / (float) topTot) : 0f;
        if (topLav < 0.30f) return false;

        int rcTot = 0, rcHit = 0;
        int ry0 = clamp(Math.round(0.14f * h), 0, h - 1);
        int ry1 = clamp(Math.round(0.90f * h), ry0 + 1, h);
        int rx0 = clamp(Math.round(0.62f * w), 0, w - 1);
        int rx1 = clamp(Math.round(0.86f * w), rx0 + 1, w);
        for (int y = ry0; y < ry1; y += 4) {
            int rowOff = y * w;
            for (int x = rx0; x < rx1; x += 4) {
                int px = argb[rowOff + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                int mn = Math.min(r, Math.min(g, b));
                int mx = Math.max(r, Math.max(g, b));
                rcTot++;
                if (mn > 170 && (mx - mn) < 35) rcHit++;
            }
        }
        if (rcTot > 0 && (rcHit / (float) rcTot) >= 0.55f) return true;

        int lcTot = 0, lcHit = 0;
        int ly0 = clamp(Math.round(0.40f * h), 0, h - 1);
        int ly1 = clamp(Math.round(0.92f * h), ly0 + 1, h);
        int lx0 = clamp(Math.round(0.06f * w), 0, w - 1);
        int lx1 = clamp(Math.round(0.44f * w), lx0 + 1, w);
        for (int y = ly0; y < ly1; y += 4) {
            int rowOff = y * w;
            for (int x = lx0; x < lx1; x += 4) {
                int px = argb[rowOff + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                int mn = Math.min(r, Math.min(g, b));
                int mx = Math.max(r, Math.max(g, b));
                lcTot++;
                if (mn > 170 && (mx - mn) < 35) lcHit++;
            }
        }
        return lcTot > 0 && (lcHit / (float) lcTot) >= 0.55f;
    }

    /**
     * Positive Open-World / Lobby top-right 7-icon bar detector.
     * Egg Heist only shows 3 icons in [0.16..0.32]*h from right; Open World shows 4+ bright white
     * icons across [0.40..0.72]*h from right.
     */
    boolean detectOpenWorldTopBar(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return false;
        if (detectBagOrLootScreen(argb, w, h)) return false;
        int x0 = clamp(Math.round(w - 0.72f * h), 0, w - 1);
        int x1 = clamp(Math.round(w - 0.40f * h), x0 + 1, w);
        int y0 = clamp(Math.round(0.025f * h), 0, h - 1);
        int y1 = clamp(Math.round(0.085f * h), y0 + 1, h);
        int rw = x1 - x0;
        int total = rw * (y1 - y0);
        int whiteTotal = 0;
        int[] colWhite = new int[rw];
        for (int y = y0; y < y1; y++) {
            int rowOff = y * w + x0;
            for (int x = 0; x < rw; x++) {
                int px = argb[rowOff + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                int mn = Math.min(r, Math.min(g, b));
                int mx = Math.max(r, Math.max(g, b));
                if (mn > 210 && (mx - mn) < 35) {
                    whiteTotal++;
                    colWhite[x]++;
                }
            }
        }
        float whiteRatio = total > 0 ? (whiteTotal / (float) total) : 0f;
        if (whiteRatio < 0.06f) return false;
        int colThresh = Math.max(2, Math.round(0.010f * h));
        int runs = 0;
        boolean inRun = false;
        for (int x = 0; x < rw; x++) {
            boolean hit = colWhite[x] >= colThresh;
            if (hit && !inRun) {
                runs++;
                inRun = true;
            } else if (!hit) {
                inRun = false;
            }
        }
        return runs >= 3;
    }

    /**
     * Locate the top-left circular minimap's yellow player arrow center and heading angle.
     *
     * Note: The game draws a bright yellow sun/moon weather icon below the minimap at
     * y ~= 0.239 * h. Keeping the search band height-anchored in x in [0.14*h .. 0.38*h],
     * y in [0.09*h .. 0.20*h] and rejecting bag/loot screens prevents false anchors.
     */
    MinimapAnchor locateMinimap(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return null;
        if (frameRgbStd(argb, w, h, Math.max(2, h / 120)) < 30.0f) return null;
        if (detectBagOrLootScreen(argb, w, h)) return null;

        int x0 = clamp(Math.round(h * 0.14f), 0, w - 1);
        int x1 = clamp(Math.round(h * 0.38f), x0 + 20, w);
        int y0 = Math.round(h * 0.09f);
        int y1 = Math.round(h * 0.20f);
        int rw = x1 - x0;
        int rh = y1 - y0;
        if (rw < 20 || rh < 20) return null;

        float scaleH = h / 720.0f;
        int minPx = Math.max(5, Math.round(10 * scaleH * scaleH));
        int maxBlob = Math.round(260 * scaleH * scaleH);

        byte[] mask = new byte[rw * rh];
        int totalYellow = 0;
        for (int y = 0; y < rh; y++) {
            int srcRow = (y0 + y) * w + x0;
            int dstRow = y * rw;
            for (int x = 0; x < rw; x++) {
                int px = argb[srcRow + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                if (r > 180 && g > 150 && b < 130 && (r - b) > 85) {
                    mask[dstRow + x] = 1;
                    totalYellow++;
                }
            }
        }
        if (totalYellow < minPx) return null;

        int cell = Math.max(8, Math.round(16 * scaleH));
        List<Peak> peaks = findGridPeaks(mask, rw, rh, cell, minPx, maxBlob, 6);
        if (peaks.isEmpty()) return null;

        float expCx = h * 0.270f;
        float expCy = h * 0.153f;
        Peak best = null;
        float bestDist = Float.POSITIVE_INFINITY;
        for (Peak p : peaks) {
            float px = x0 + p.x;
            float py = y0 + p.y;
            float d = (float) Math.hypot(px - expCx, py - expCy);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        if (best == null) return null;

        float cx = x0 + best.x;
        float cy = y0 + best.y;
        float maxRadius = 0.025f * h;
        float maxR2 = maxRadius * maxRadius;
        int sx0 = clamp(Math.round(cx - maxRadius), 0, w - 1);
        int sx1 = clamp(Math.round(cx + maxRadius), 0, w - 1);
        int sy0 = clamp(Math.round(cy - maxRadius), 0, h - 1);
        int sy1 = clamp(Math.round(cy + maxRadius), 0, h - 1);

        double sumX = 0.0, sumY = 0.0;
        int inCnt = 0;
        float farD2 = -1f;
        float tipX = cx, tipY = cy;
        for (int y = sy0; y <= sy1; y++) {
            int row = y * w;
            for (int x = sx0; x <= sx1; x++) {
                float dx = x - cx, dy = y - cy;
                if (dx * dx + dy * dy > maxR2) continue;
                int px = argb[row + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                if (r > 180 && g > 150 && b < 130 && (r - b) > 85) {
                    sumX += x;
                    sumY += y;
                    inCnt++;
                }
            }
        }
        if (inCnt < minPx) return null;
        cx = (float) (sumX / inCnt);
        cy = (float) (sumY / inCnt);

        for (int y = sy0; y <= sy1; y++) {
            int row = y * w;
            for (int x = sx0; x <= sx1; x++) {
                float dx = x - cx, dy = y - cy;
                float d2 = dx * dx + dy * dy;
                if (d2 > maxR2) continue;
                int px = argb[row + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                if (r > 180 && g > 150 && b < 130 && (r - b) > 85) {
                    if (d2 > farD2) {
                        farD2 = d2;
                        tipX = x;
                        tipY = y;
                    }
                }
            }
        }
        float heading = farD2 > 1f ? (float) Math.toDegrees(Math.atan2(tipY - cy, tipX - cx)) : 0f;
        return new MinimapAnchor(cx, cy, heading, inCnt);
    }

    /**
     * Fallback entrance matching purely from the top-left minimap circle.
     */
    MinimapMatchResult matchMinimapEntrance(int[] argb, int w, int h, float cx, float cy) {
        if (grids.isEmpty()) return null;
        RingSample ring = sampleMinimapRing(argb, w, h, cx, cy);
        if (ring == null) return null;

        int bestId = -1;
        float bestScore = -1f;
        float bestPx = 0f, bestPy = 0f;
        float secondScore = -1f;
        for (MapGrid mg : grids) {
            float exG = mg.entranceX / GRID_TO_MAP;
            float eyG = mg.entranceY / GRID_TO_MAP;
            float curBest = -1f;
            float curPx = mg.entranceX;
            float curPy = mg.entranceY;
            for (int oy = -16; oy <= 16; oy += 2) {
                for (int ox = -16; ox <= 16; ox += 2) {
                    float gx = exG + ox;
                    float gy = eyG + oy;
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    if (ncc > curBest) {
                        curBest = ncc;
                        curPx = gx * GRID_TO_MAP;
                        curPy = gy * GRID_TO_MAP;
                    }
                }
            }
            if (bestId < 0 || curBest > bestScore) {
                if (bestId >= 0) secondScore = bestScore;
                bestId = mg.mapId;
                bestScore = curBest;
                bestPx = curPx;
                bestPy = curPy;
            } else if (curBest > secondScore) {
                secondScore = curBest;
            }
        }
        float margin = bestScore - Math.max(-1f, secondScore);
        if (bestId >= 0 && bestScore >= 0.65f && margin >= 0.05f) {
            return new MinimapMatchResult(bestId, bestScore, margin, bestPx, bestPy);
        }
        return null;
    }

    /**
     * Score the 3 fixed top-right Egg Heist HUD icons (!, bag, compass).
     * Returns NCC scores in [-1..1] for each icon, or null on non-landscape/tiny frames.
     */
    float[] scoreEggHeistHud(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return null;
        float[] scores = {-1f, -1f, -1f};
        float[] sample = new float[256];
        float[] dxOff = {-0.008f * h, 0f, 0.008f * h};
        float[] dyOff = {-0.006f * h, 0f, 0.006f * h};
        float cyBase = EGG_HUD_CY_H * h;
        float half = EGG_HUD_HALF_H * h;
        float step = (half * 2f) / 16f;

        for (int t = 0; t < 3; t++) {
            float cxBase = w - EGG_HUD_FROM_RIGHT_H[t] * h;
            float[] tmpl = EGG_HUD_TMPL_NORM[t];
            float best = -1f;
            for (float dy : dyOff) {
                float y0 = cyBase + dy - half + step * 0.5f;
                for (float dx : dxOff) {
                    float x0 = cxBase + dx - half + step * 0.5f;
                    double sum = 0.0;
                    for (int gy = 0; gy < 16; gy++) {
                        int sy = clamp(Math.round(y0 + gy * step), 0, h - 1);
                        int row = sy * w;
                        int dRow = gy * 16;
                        for (int gx = 0; gx < 16; gx++) {
                            int sx = clamp(Math.round(x0 + gx * step), 0, w - 1);
                            int px = argb[row + sx];
                            int r = (px >> 16) & 0xff;
                            int g = (px >> 8) & 0xff;
                            int b = px & 0xff;
                            int mn = Math.min(r, Math.min(g, b));
                            int mx = Math.max(r, Math.max(g, b));
                            float wh = Math.max(0f, mn - 1.5f * (mx - mn));
                            sample[dRow + gx] = wh;
                            sum += wh;
                        }
                    }
                    float mean = (float) (sum / 256.0);
                    double sq = 0.0;
                    double dot = 0.0;
                    for (int i = 0; i < 256; i++) {
                        float c = sample[i] - mean;
                        sq += c * c;
                        dot += c * tmpl[i];
                    }
                    float ncc = sq > 1e-3 ? (float) (dot / Math.sqrt(sq)) : -1f;
                    if (ncc > best) best = ncc;
                }
            }
            scores[t] = best;
        }
        return scores;
    }

    boolean detectEggHeistHud(int[] argb, int w, int h) {
        float[] s = scoreEggHeistHud(argb, w, h);
        if (s == null) return false;
        int hits = 0;
        for (int i = 0; i < 3; i++) {
            if (s[i] >= 0.62f) hits++;
        }
        float avg = (s[0] + s[1] + s[2]) / 3f;
        return (hits == 3 && avg >= 0.62f) || (hits >= 2 && avg >= 0.68f);
    }

    private static void sampleLuminancePatch(int[] argb, int w, int h,
                                             float x0, float y0, float pw, float ph,
                                             int cols, int rows, float[] out) {
        int idx = 0;
        for (int r = 0; r < rows; r++) {
            int sy = clamp(Math.round(y0 + ((r + 0.5f) / rows) * ph), 0, h - 1);
            int rowOff = sy * w;
            for (int c = 0; c < cols; c++) {
                int sx = clamp(Math.round(x0 + ((c + 0.5f) / cols) * pw), 0, w - 1);
                int px = argb[rowOff + sx];
                int rr = (px >> 16) & 0xff;
                int gg = (px >> 8) & 0xff;
                int bb = px & 0xff;
                out[idx++] = 0.299f * rr + 0.587f * gg + 0.114f * bb;
            }
        }
    }

    private static float nccWithNormTemplate(float[] patch, float[] normTmpl) {
        int n = normTmpl.length;
        double sum = 0.0;
        for (int i = 0; i < n; i++) sum += patch[i];
        float mean = (float) (sum / n);
        double sq = 0.0;
        double dot = 0.0;
        for (int i = 0; i < n; i++) {
            float c = patch[i] - mean;
            sq += c * c;
            dot += c * normTmpl[i];
        }
        return sq > 1e-2 ? (float) (dot / Math.sqrt(sq)) : -1f;
    }

    /**
     * Detect the Egg Heist end-of-match settlement screen (探险成功 / 探险失败).
     * Anchored on the bottom-right white pill [🏠 下一步] and the top-left "探险" title.
     */
    boolean detectMatchEndScreen(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return false;

        float pw = END_PILL_W_H * h;
        float ph = END_PILL_H_H * h;
        float[] pillPatch = new float[END_PILL_COLS * END_PILL_ROWS];
        float[] bestPillPatch = new float[END_PILL_COLS * END_PILL_ROWS];
        float[] pillDy = {-0.014f, -0.007f, 0f, 0.007f, 0.014f};
        float[] pillDx = {-0.024f, -0.012f, 0f, 0.012f, 0.024f};

        float bestPillNcc = -1f;
        float bestX0 = 0f, bestY0 = 0f;
        for (float dy : pillDy) {
            float cy = (END_PILL_CY_H + dy) * h;
            for (float dx : pillDx) {
                float cx = w - (END_PILL_FROM_RIGHT_H + dx) * h;
                float x0 = cx - pw * 0.5f;
                float y0 = cy - ph * 0.5f;
                sampleLuminancePatch(argb, w, h, x0, y0, pw, ph, END_PILL_COLS, END_PILL_ROWS, pillPatch);
                float ncc = nccWithNormTemplate(pillPatch, END_PILL_NORM);
                if (ncc > bestPillNcc) {
                    bestPillNcc = ncc;
                    bestX0 = x0;
                    bestY0 = y0;
                    System.arraycopy(pillPatch, 0, bestPillPatch, 0, pillPatch.length);
                }
            }
        }
        if (bestPillNcc < 0.72f) return false;

        int ix0 = clamp((int) (bestX0 + pw * 0.06f), 0, w - 1);
        int ix1 = clamp((int) (bestX0 + pw * 0.94f), 0, w);
        int iy0 = clamp((int) (bestY0 + ph * 0.14f), 0, h - 1);
        int iy1 = clamp((int) (bestY0 + ph * 0.86f), 0, h);
        int totalPx = 0, whitePx = 0;
        for (int y = iy0; y < iy1; y += 2) {
            int rowOff = y * w;
            for (int x = ix0; x < ix1; x += 2) {
                int px = argb[rowOff + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                int mn = Math.min(r, Math.min(g, b));
                int mx = Math.max(r, Math.max(g, b));
                totalPx++;
                if (mn > 200 && (mx - mn) < 35) whitePx++;
            }
        }
        float whiteRatio = totalPx > 0 ? (whitePx / (float) totalPx) : 0f;
        if (whiteRatio < 0.58f) return false;

        double centerSum = 0.0;
        int centerCnt = 0;
        for (int r = 2; r < 8; r++) {
            int rowOff = r * END_PILL_COLS;
            for (int c = 4; c < 28; c++) {
                centerSum += bestPillPatch[rowOff + c];
                centerCnt++;
            }
        }
        float centerMean = centerCnt > 0 ? (float) (centerSum / centerCnt) : 0f;

        int ay = clamp(Math.round(bestY0 - ph * 0.25f), 0, h - 1);
        int by = clamp(Math.round(bestY0 + ph * 1.25f), 0, h - 1);
        double borderSum = 0.0;
        int spanX = Math.max(1, (ix1 - 1) - ix0);
        for (int i = 0; i < 16; i++) {
            int sx = clamp(ix0 + Math.round((i / 15f) * spanX), 0, w - 1);
            int pA = argb[ay * w + sx];
            int pB = argb[by * w + sx];
            float lumA = 0.299f * ((pA >> 16) & 0xff) + 0.587f * ((pA >> 8) & 0xff) + 0.114f * (pA & 0xff);
            float lumB = 0.299f * ((pB >> 16) & 0xff) + 0.587f * ((pB >> 8) & 0xff) + 0.114f * (pB & 0xff);
            borderSum += 0.5 * (lumA + lumB);
        }
        float borderDiff = centerMean - (float) (borderSum / 16.0);
        if (borderDiff < 55f) return false;

        float tw = END_TITLE_W_H * h;
        float th = END_TITLE_H_H * h;
        float[] titlePatch = new float[END_TITLE_COLS * END_TITLE_ROWS];
        float[] titleDy = {-0.012f, 0f, 0.012f};
        float[] titleDx = {-0.030f, -0.015f, 0f, 0.015f, 0.030f};
        float bestTitleNcc = -1f;
        for (float dy : titleDy) {
            float cy = (END_TITLE_CY_H + dy) * h;
            for (float dx : titleDx) {
                float cx = (END_TITLE_FROM_LEFT_H + dx) * h;
                sampleLuminancePatch(argb, w, h, cx - tw * 0.5f, cy - th * 0.5f, tw, th,
                    END_TITLE_COLS, END_TITLE_ROWS, titlePatch);
                float ncc = nccWithNormTemplate(titlePatch, END_TITLE_NORM);
                if (ncc > bestTitleNcc) bestTitleNcc = ncc;
            }
        }
        if (bestTitleNcc >= 0.52f) {
            return true;
        }
        // Fallback for alternate failure titles (e.g. "撤离失败") or occluded top-left title
        return bestPillNcc >= 0.84f && whiteRatio >= 0.68f && borderDiff >= 75f
            && !detectEggHeistHud(argb, w, h) && locateMinimap(argb, w, h) == null;
    }

    /**
     * Track player position inside a known dungeon from the fixed North-Up top-left minimap.
     */
    TrackResult trackMinimap(int mapId, int[] argb, int w, int h, float cx, float cy,
                             float lastMapX, float lastMapY, boolean globalSearch) {
        return trackMinimap(mapId, argb, w, h, cx, cy, lastMapX, lastMapY, 96f, globalSearch);
    }

    /**
     * Track player position with motion-prior radius (local) and identical-room nearest-peak
     * tie-breaking (global).
     */
    TrackResult trackMinimap(int mapId, int[] argb, int w, int h, float cx, float cy,
                             float lastMapX, float lastMapY, float maxMovePx, boolean globalSearch) {
        MapGrid mg = byId.get(mapId);
        if (mg == null) return null;
        RingSample ring = sampleMinimapRing(argb, w, h, cx, cy);
        if (ring == null) return null;

        if (!globalSearch) {
            float baseX = lastMapX / GRID_TO_MAP;
            float baseY = lastMapY / GRID_TO_MAP;
            int radG = clamp(Math.round(maxMovePx / GRID_TO_MAP), 10, 32);
            float bestPen = -9f;
            float bestRawNcc = -1f;
            float bestGx = baseX;
            float bestGy = baseY;
            for (int oy = -radG; oy <= radG; oy += 2) {
                for (int ox = -radG; ox <= radG; ox += 2) {
                    float gx = clampFloat(baseX + ox, 0f, GRID_SIZE - 1f);
                    float gy = clampFloat(baseY + oy, 0f, GRID_SIZE - 1f);
                    int ig = clamp(Math.round(gy), 0, GRID_SIZE - 1);
                    int jg = clamp(Math.round(gx), 0, GRID_SIZE - 1);
                    if ((mg.lum512[ig * GRID_SIZE + jg] & 0xff) < 24) continue;
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    float dNorm = (float) Math.hypot(gx - baseX, gy - baseY) / Math.max(1f, radG);
                    float pen = ncc - 0.10f * dNorm * dNorm;
                    if (pen > bestPen) {
                        bestPen = pen;
                        bestRawNcc = ncc;
                        bestGx = gx;
                        bestGy = gy;
                    }
                }
            }
            float rx = bestGx;
            float ry = bestGy;
            for (int oy = -2; oy <= 2; oy++) {
                for (int ox = -2; ox <= 2; ox++) {
                    float gx = clampFloat(rx + ox, 0f, GRID_SIZE - 1f);
                    float gy = clampFloat(ry + oy, 0f, GRID_SIZE - 1f);
                    int ig = clamp(Math.round(gy), 0, GRID_SIZE - 1);
                    int jg = clamp(Math.round(gx), 0, GRID_SIZE - 1);
                    if ((mg.lum512[ig * GRID_SIZE + jg] & 0xff) < 24) continue;
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    float dNorm = (float) Math.hypot(gx - baseX, gy - baseY) / Math.max(1f, radG);
                    float pen = ncc - 0.10f * dNorm * dNorm;
                    if (pen > bestPen) {
                        bestPen = pen;
                        bestRawNcc = ncc;
                        bestGx = gx;
                        bestGy = gy;
                    }
                }
            }
            if (bestRawNcc <= -1f) return null;
            return new TrackResult(bestGx * GRID_TO_MAP, bestGy * GRID_TO_MAP, bestRawNcc, false, 0f);
        }

        // Global coarse scan across map.bounds (step 4 on 512x512 grid), keeping top 5
        // spatially separated peaks (>= 12 grid cells apart) so one wrong room cannot
        // crowd out all refinement slots.
        int minGx = clamp((int) Math.floor(mg.bounds[0] / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int minGy = clamp((int) Math.floor(mg.bounds[1] / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int maxGx = clamp((int) Math.ceil(mg.bounds[2] / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int maxGy = clamp((int) Math.ceil(mg.bounds[3] / GRID_TO_MAP), 0, GRID_SIZE - 1);

        final int peakCount = 5;
        final float minSepSq = 12f * 12f;
        float[] topScore = {-1f, -1f, -1f, -1f, -1f};
        float[] topX = new float[peakCount];
        float[] topY = new float[peakCount];

        for (int gy = minGy; gy <= maxGy; gy += 4) {
            int row = gy * GRID_SIZE;
            for (int gx = minGx; gx <= maxGx; gx += 4) {
                if ((mg.lum512[row + gx] & 0xff) < 24) continue;
                float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                if (ncc <= 0f) continue;

                int nearIdx = -1;
                for (int k = 0; k < peakCount; k++) {
                    if (topScore[k] >= 0f) {
                        float dx = gx - topX[k];
                        float dy = gy - topY[k];
                        if (dx * dx + dy * dy < minSepSq) {
                            nearIdx = k;
                            break;
                        }
                    }
                }
                if (nearIdx >= 0) {
                    if (ncc > topScore[nearIdx]) {
                        topScore[nearIdx] = ncc;
                        topX[nearIdx] = gx;
                        topY[nearIdx] = gy;
                        while (nearIdx > 0 && topScore[nearIdx] > topScore[nearIdx - 1]) {
                            float ts = topScore[nearIdx - 1]; topScore[nearIdx - 1] = topScore[nearIdx]; topScore[nearIdx] = ts;
                            float tx = topX[nearIdx - 1]; topX[nearIdx - 1] = topX[nearIdx]; topX[nearIdx] = tx;
                            float ty = topY[nearIdx - 1]; topY[nearIdx - 1] = topY[nearIdx]; topY[nearIdx] = ty;
                            nearIdx--;
                        }
                    }
                    continue;
                }
                if (ncc > topScore[peakCount - 1]) {
                    int pos = peakCount - 1;
                    while (pos > 0 && ncc > topScore[pos - 1]) {
                        topScore[pos] = topScore[pos - 1];
                        topX[pos] = topX[pos - 1];
                        topY[pos] = topY[pos - 1];
                        pos--;
                    }
                    topScore[pos] = ncc;
                    topX[pos] = gx;
                    topY[pos] = gy;
                }
            }
        }

        float[] refX = new float[peakCount];
        float[] refY = new float[peakCount];
        float[] refNcc = {-1f, -1f, -1f, -1f, -1f};
        int top1Idx = -1;
        float top1Ncc = -1f;
        for (int k = 0; k < peakCount; k++) {
            if (topScore[k] < 0f) continue;
            float pBest = -1f;
            float pGx = topX[k];
            float pGy = topY[k];
            for (int oy = -4; oy <= 4; oy++) {
                for (int ox = -4; ox <= 4; ox++) {
                    float gx = clampFloat(topX[k] + ox, 0f, GRID_SIZE - 1f);
                    float gy = clampFloat(topY[k] + oy, 0f, GRID_SIZE - 1f);
                    int ig = clamp(Math.round(gy), 0, GRID_SIZE - 1);
                    int jg = clamp(Math.round(gx), 0, GRID_SIZE - 1);
                    if ((mg.lum512[ig * GRID_SIZE + jg] & 0xff) < 24) continue;
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    if (ncc > pBest) {
                        pBest = ncc;
                        pGx = gx;
                        pGy = gy;
                    }
                }
            }
            refX[k] = pGx;
            refY[k] = pGy;
            refNcc[k] = pBest;
            if (pBest > top1Ncc) {
                top1Ncc = pBest;
                top1Idx = k;
            }
        }
        if (top1Idx < 0 || top1Ncc < 0.48f) return null;

        float top2Ncc = -1f;
        for (int k = 0; k < peakCount; k++) {
            if (k == top1Idx || refNcc[k] < 0f) continue;
            float dx = refX[k] - refX[top1Idx];
            float dy = refY[k] - refY[top1Idx];
            if (dx * dx + dy * dy >= 10f * 10f && refNcc[k] > top2Ncc) {
                top2Ncc = refNcc[k];
            }
        }
        float margin = top1Ncc - Math.max(-1f, top2Ncc);

        // Identical-room tie-breaker: among near-tied peaks (within 0.045 NCC of top1),
        // prefer the one closest to the player's last known position.
        int chosenIdx = top1Idx;
        if (lastMapX > 0f && lastMapY > 0f) {
            float bestDist = Float.POSITIVE_INFINITY;
            for (int k = 0; k < peakCount; k++) {
                if (refNcc[k] >= top1Ncc - 0.045f) {
                    float px = refX[k] * GRID_TO_MAP;
                    float py = refY[k] * GRID_TO_MAP;
                    float d = (float) Math.hypot(px - lastMapX, py - lastMapY);
                    if (d < bestDist) {
                        bestDist = d;
                        chosenIdx = k;
                    }
                }
            }
        }
        return new TrackResult(refX[chosenIdx] * GRID_TO_MAP, refY[chosenIdx] * GRID_TO_MAP,
                refNcc[chosenIdx], true, margin);
    }

    private static final class RingSample {
        final float[] centeredS;
        final float sNorm;
        final float[] ox;
        final float[] oy;
        final int count;

        RingSample(float[] centeredS, float sNorm, float[] ox, float[] oy, int count) {
            this.centeredS = centeredS;
            this.sNorm = sNorm;
            this.ox = ox;
            this.oy = oy;
            this.count = count;
        }
    }

    private static RingSample sampleMinimapRing(int[] argb, int w, int h, float cx, float cy) {
        float scMini = h / MINIMAP_SCALE_DIVISOR;
        float rMin = 0.025f * h;
        float rMax = 0.086f * h;
        float rMinSq = rMin * rMin;
        float rMaxSq = rMax * rMax;
        int step = Math.max(2, Math.round(0.0055f * h));
        int maxR = (int) Math.ceil(rMax);
        int cap = ((2 * maxR / step + 2) * (2 * maxR / step + 2));

        float[] sv = new float[cap];
        float[] ox = new float[cap];
        float[] oy = new float[cap];
        int count = 0;
        double sSum = 0.0;
        float invScale = 1.0f / (scMini * GRID_TO_MAP);

        for (int dy = -maxR; dy <= maxR; dy += step) {
            for (int dx = -maxR; dx <= maxR; dx += step) {
                float d2 = dx * dx + dy * dy;
                if (d2 < rMinSq || d2 > rMaxSq) continue;
                int sx = Math.round(cx + dx);
                int sy = Math.round(cy + dy);
                if (sx < 0 || sx >= w || sy < 0 || sy >= h) continue;
                int px = argb[sy * w + sx];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                sv[count] = lum;
                ox[count] = dx * invScale;
                oy[count] = dy * invScale;
                sSum += lum;
                count++;
            }
        }
        if (count < 24) return null;
        float sMean = (float) (sSum / count);
        double sSq = 0.0;
        for (int i = 0; i < count; i++) {
            float c = sv[i] - sMean;
            sv[i] = c;
            sSq += c * c;
        }
        float sNorm = (float) Math.sqrt(sSq);
        if (sNorm < 1e-2f) return null;
        return new RingSample(sv, sNorm, ox, oy, count);
    }

    private static float evalRingNcc(byte[] lum512, float gx, float gy, RingSample ring) {
        int n = ring.count;
        double mSum = 0.0;
        double mSq = 0.0;
        double dot = 0.0;
        for (int i = 0; i < n; i++) {
            int mx = clamp(Math.round(gx + ring.ox[i]), 0, GRID_SIZE - 1);
            int my = clamp(Math.round(gy + ring.oy[i]), 0, GRID_SIZE - 1);
            float m = lum512[my * GRID_SIZE + mx] & 0xff;
            mSum += m;
            mSq += m * m;
            dot += ring.centeredS[i] * m;
        }
        // Because centeredS sums to 0, dot(centeredS, m - mMean) == dot(centeredS, m).
        double varM = mSq - (mSum * mSum) / n;
        if (varM <= 1e-3) return -1f;
        return (float) (dot / (ring.sNorm * Math.sqrt(varM)));
    }

    private static float computeNcc(float[] sv, float[] mv, int n, float sMean, float mMean) {
        double sSq = 0.0;
        double mSq = 0.0;
        double dot = 0.0;
        for (int i = 0; i < n; i++) {
            float sc = sv[i] - sMean;
            float mc = mv[i] - mMean;
            sSq += sc * sc;
            mSq += mc * mc;
            dot += sc * mc;
        }
        double denom = Math.sqrt(sSq * mSq);
        if (denom < 1e-3) return 0f;
        return (float) (dot / denom);
    }

    private static List<Peak> findGridPeaks(byte[] mask, int w, int h, int cell,
                                            int minPx, int maxBlob, int maxPeaks) {
        int gw = (w + cell - 1) / cell;
        int gh = (h + cell - 1) / cell;
        int[] bCount = new int[gw * gh];
        float[] bSumX = new float[gw * gh];
        float[] bSumY = new float[gw * gh];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int gyOff = (y / cell) * gw;
            for (int x = 0; x < w; x++) {
                if (mask[row + x] != 0) {
                    int bi = gyOff + (x / cell);
                    bCount[bi]++;
                    bSumX[bi] += x;
                    bSumY[bi] += y;
                }
            }
        }
        List<Integer> active = new ArrayList<>();
        for (int i = 0; i < bCount.length; i++) {
            if (bCount[i] > 0) active.add(i);
        }
        active.sort((a, b) -> Integer.compare(bCount[b], bCount[a]));
        boolean[] used = new boolean[bCount.length];
        List<Peak> peaks = new ArrayList<>();
        for (int bi : active) {
            if (used[bi]) continue;
            int gx = bi % gw;
            int gy = bi / gw;
            int cnt = 0;
            double sx = 0.0;
            double sy = 0.0;
            for (int dy = -1; dy <= 1; dy++) {
                int ny = gy + dy;
                if (ny < 0 || ny >= gh) continue;
                for (int dx = -1; dx <= 1; dx++) {
                    int nx = gx + dx;
                    if (nx < 0 || nx >= gw) continue;
                    int ni = ny * gw + nx;
                    if (bCount[ni] > 0 && !used[ni]) {
                        used[ni] = true;
                        cnt += bCount[ni];
                        sx += bSumX[ni];
                        sy += bSumY[ni];
                    }
                }
            }
            if (cnt >= minPx && cnt < maxBlob) {
                peaks.add(new Peak(cnt, (float) (sx / cnt), (float) (sy / cnt)));
            }
        }
        peaks.sort(Comparator.comparingInt((Peak p) -> p.count).reversed());
        if (peaks.size() > maxPeaks) {
            return new ArrayList<>(peaks.subList(0, maxPeaks));
        }
        return peaks;
    }

    static final int MOTION_COLS = 24;
    static final int MOTION_ROWS = 12;
    static final int MOTION_LEN = MOTION_COLS * MOTION_ROWS;

    static void sampleMotionGrid(int[] argb, int w, int h, byte[] out288) {
        float x0 = w * 0.18f;
        float xSpan = w * 0.64f;
        float y0 = h * 0.16f;
        float ySpan = h * 0.64f;
        int idx = 0;
        for (int r = 0; r < MOTION_ROWS; r++) {
            int sy = clamp(Math.round(y0 + ((r + 0.5f) / MOTION_ROWS) * ySpan), 0, h - 1);
            int row = sy * w;
            for (int c = 0; c < MOTION_COLS; c++) {
                int sx = clamp(Math.round(x0 + ((c + 0.5f) / MOTION_COLS) * xSpan), 0, w - 1);
                int px = argb[row + sx];
                int rr = (px >> 16) & 0xff;
                int gg = (px >> 8) & 0xff;
                int bb = px & 0xff;
                out288[idx++] = (byte) ((299 * rr + 587 * gg + 114 * bb) / 1000);
            }
        }
    }

    static boolean detectFrameMotion(byte[] prev288, byte[] curr288) {
        if (prev288 == null || curr288 == null || prev288.length < MOTION_LEN || curr288.length < MOTION_LEN) {
            return false;
        }
        int sumDiff = 0;
        int changed = 0;
        for (int i = 0; i < MOTION_LEN; i++) {
            int d = Math.abs((curr288[i] & 0xff) - (prev288[i] & 0xff));
            sumDiff += d;
            if (d >= 14) changed++;
        }
        float meanDiff = sumDiff / (float) MOTION_LEN;
        float changedRatio = changed / (float) MOTION_LEN;
        return (meanDiff >= 6.5f && changedRatio >= 0.14f) || meanDiff >= 11.0f;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    private static float clampFloat(float v, float lo, float hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
