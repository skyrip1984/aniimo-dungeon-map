package local.aniimo.dungeonmap.mobile;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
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
        final float mapX;
        final float mapY;

        MinimapMatchResult(int mapId, float ncc, float mapX, float mapY) {
            this.mapId = mapId;
            this.ncc = ncc;
            this.mapX = mapX;
            this.mapY = mapY;
        }
    }

    static final class TrackResult {
        final float mapX;
        final float mapY;
        final float ncc;
        final boolean global;

        TrackResult(float mapX, float mapY, float ncc, boolean global) {
            this.mapX = mapX;
            this.mapY = mapY;
            this.ncc = ncc;
            this.global = global;
        }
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

    VisionMatcher(List<MapGrid> grids) {
        this.grids = grids;
        for (MapGrid g : grids) {
            byId.put(g.mapId, g);
        }
    }

    static VisionMatcher loadFromStream(InputStream gzStream, List<MapRepository.Dungeon> maps)
            throws IOException {
        Map<Integer, MapRepository.Dungeon> meta = new HashMap<>();
        for (MapRepository.Dungeon m : maps) {
            meta.put(m.id, m);
        }
        List<MapGrid> loaded = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(new GZIPInputStream(gzStream, 16384)))) {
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
        if (argb == null || w <= h || h < 180 || grids.isEmpty()) return null;

        int step = Math.max(1, Math.round(h / 360.0f));
        int w4 = w / step;
        int h4 = h / step;
        if (w4 < 160 || h4 < 120) return null;

        int n4 = w4 * h4;
        byte[] rr = new byte[n4];
        byte[] gg = new byte[n4];
        byte[] bb = new byte[n4];
        float[] lum4 = new float[n4];

        double sum = 0.0;
        double sumSq = 0.0;
        for (int y4 = 0; y4 < h4; y4++) {
            int sy = Math.min(h - 1, y4 * step);
            int srcRow = sy * w;
            int dstRow = y4 * w4;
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
                sum += r + g + b;
                sumSq += r * r + g * g + b * b;
            }
        }
        double mean = sum / (3.0 * n4);
        double std = Math.sqrt(Math.max(0.0, sumSq / (3.0 * n4) - mean * mean));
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
            for (int x = roiX0; x < roiX1; x++) {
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
     * Locate the top-left circular minimap's yellow player arrow center and heading angle.
     */
    MinimapAnchor locateMinimap(int[] argb, int w, int h) {
        if (argb == null || w <= h || h < 180) return null;
        if (frameRgbStd(argb, w, h, Math.max(2, h / 120)) < 38.0f) return null;

        int x0 = Math.round(w * 0.05f);
        int x1 = Math.round(w * 0.22f);
        int y0 = Math.round(h * 0.08f);
        int y1 = Math.round(h * 0.25f);

        float scaleH = h / 720.0f;
        int minPx = Math.max(6, Math.round(18 * scaleH * scaleH));
        int maxPx = Math.round(260 * scaleH * scaleH);

        int count = 0;
        double sumX = 0.0;
        double sumY = 0.0;
        int cap = Math.max(maxPx + 1, 64);
        int[] xs = new int[cap];
        int[] ys = new int[cap];

        for (int y = y0; y < y1; y++) {
            int row = y * w;
            for (int x = x0; x < x1; x++) {
                int px = argb[row + x];
                int r = (px >> 16) & 0xff;
                int g = (px >> 8) & 0xff;
                int b = px & 0xff;
                if (r > 210 && g > 180 && b < 115 && (r - b) > 115) {
                    if (count >= maxPx) return null;
                    xs[count] = x;
                    ys[count] = y;
                    sumX += x;
                    sumY += y;
                    count++;
                }
            }
        }
        if (count < minPx) return null;

        float cx = (float) (sumX / count);
        float cy = (float) (sumY / count);
        float maxRadius = 0.025f * h;
        float maxR2 = maxRadius * maxRadius;
        float farD2 = -1f;
        float tipX = cx;
        float tipY = cy;
        int insideCount = 0;

        for (int i = 0; i < count; i++) {
            float dx = xs[i] - cx;
            float dy = ys[i] - cy;
            float d2 = dx * dx + dy * dy;
            if (d2 <= maxR2) {
                insideCount++;
                if (d2 > farD2) {
                    farD2 = d2;
                    tipX = xs[i];
                    tipY = ys[i];
                }
            }
        }
        // Reject scattered yellow particles/effects that are not a compact player arrow.
        if (insideCount < Math.round(count * 0.78f)) return null;
        float heading = farD2 > 1f ? (float) Math.toDegrees(Math.atan2(tipY - cy, tipX - cx)) : 0f;
        return new MinimapAnchor(cx, cy, heading, count);
    }

    /**
     * Fallback entrance matching purely from the top-left minimap circle.
     */
    MinimapMatchResult matchMinimapEntrance(int[] argb, int w, int h, float cx, float cy) {
        if (grids.isEmpty()) return null;
        RingSample ring = sampleMinimapRing(argb, w, h, cx, cy);
        if (ring == null) return null;

        MinimapMatchResult best = null;
        float secondNcc = -1f;
        for (MapGrid mg : grids) {
            float exG = mg.entranceX / GRID_TO_MAP;
            float eyG = mg.entranceY / GRID_TO_MAP;
            float bestNcc = -1f;
            float bestPx = mg.entranceX;
            float bestPy = mg.entranceY;
            for (int oy = -16; oy <= 16; oy += 2) {
                for (int ox = -16; ox <= 16; ox += 2) {
                    float gx = exG + ox;
                    float gy = eyG + oy;
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    if (ncc > bestNcc) {
                        bestNcc = ncc;
                        bestPx = gx * GRID_TO_MAP;
                        bestPy = gy * GRID_TO_MAP;
                    }
                }
            }
            if (best == null || bestNcc > best.ncc) {
                if (best != null) secondNcc = best.ncc;
                best = new MinimapMatchResult(mg.mapId, bestNcc, bestPx, bestPy);
            } else if (bestNcc > secondNcc) {
                secondNcc = bestNcc;
            }
        }
        if (best != null && best.ncc >= 0.68f && (best.ncc - secondNcc) >= 0.06f) {
            return best;
        }
        return null;
    }

    /**
     * Track player position inside a known dungeon from the fixed North-Up top-left minimap.
     */
    TrackResult trackMinimap(int mapId, int[] argb, int w, int h, float cx, float cy,
                             float lastMapX, float lastMapY, boolean globalSearch) {
        MapGrid mg = byId.get(mapId);
        if (mg == null) return null;
        RingSample ring = sampleMinimapRing(argb, w, h, cx, cy);
        if (ring == null) return null;

        if (!globalSearch) {
            float baseX = lastMapX / GRID_TO_MAP;
            float baseY = lastMapY / GRID_TO_MAP;
            float bestNcc = -1f;
            float bestGx = baseX;
            float bestGy = baseY;
            for (int oy = -18; oy <= 18; oy += 2) {
                for (int ox = -18; ox <= 18; ox += 2) {
                    float gx = clampFloat(baseX + ox, 0f, GRID_SIZE - 1f);
                    float gy = clampFloat(baseY + oy, 0f, GRID_SIZE - 1f);
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    if (ncc > bestNcc) {
                        bestNcc = ncc;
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
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    if (ncc > bestNcc) {
                        bestNcc = ncc;
                        bestGx = gx;
                        bestGy = gy;
                    }
                }
            }
            return new TrackResult(bestGx * GRID_TO_MAP, bestGy * GRID_TO_MAP, bestNcc, false);
        }

        // Global coarse scan across map.bounds (step 6 on 512x512 grid), refine top 3 peaks.
        int minGx = clamp((int) Math.floor(mg.bounds[0] / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int minGy = clamp((int) Math.floor(mg.bounds[1] / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int maxGx = clamp((int) Math.ceil(mg.bounds[2] / GRID_TO_MAP), 0, GRID_SIZE - 1);
        int maxGy = clamp((int) Math.ceil(mg.bounds[3] / GRID_TO_MAP), 0, GRID_SIZE - 1);

        float[] topScore = {-1f, -1f, -1f};
        float[] topX = {0f, 0f, 0f};
        float[] topY = {0f, 0f, 0f};

        for (int gy = minGy; gy <= maxGy; gy += 6) {
            int row = gy * GRID_SIZE;
            for (int gx = minGx; gx <= maxGx; gx += 6) {
                if ((mg.lum512[row + gx] & 0xff) < 12) continue;
                float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                if (ncc > topScore[2]) {
                    if (ncc > topScore[0]) {
                        topScore[2] = topScore[1]; topX[2] = topX[1]; topY[2] = topY[1];
                        topScore[1] = topScore[0]; topX[1] = topX[0]; topY[1] = topY[0];
                        topScore[0] = ncc; topX[0] = gx; topY[0] = gy;
                    } else if (ncc > topScore[1]) {
                        topScore[2] = topScore[1]; topX[2] = topX[1]; topY[2] = topY[1];
                        topScore[1] = ncc; topX[1] = gx; topY[1] = gy;
                    } else {
                        topScore[2] = ncc; topX[2] = gx; topY[2] = gy;
                    }
                }
            }
        }

        float bestNcc = -1f;
        float bestGx = 0f;
        float bestGy = 0f;
        for (int k = 0; k < 3; k++) {
            if (topScore[k] < 0f) continue;
            for (int oy = -5; oy <= 5; oy++) {
                for (int ox = -5; ox <= 5; ox++) {
                    float gx = clampFloat(topX[k] + ox, 0f, GRID_SIZE - 1f);
                    float gy = clampFloat(topY[k] + oy, 0f, GRID_SIZE - 1f);
                    float ncc = evalRingNcc(mg.lum512, gx, gy, ring);
                    if (ncc > bestNcc) {
                        bestNcc = ncc;
                        bestGx = gx;
                        bestGy = gy;
                    }
                }
            }
        }
        if (bestNcc >= 0.52f) {
            return new TrackResult(bestGx * GRID_TO_MAP, bestGy * GRID_TO_MAP, bestNcc, true);
        }
        return null;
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

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    private static float clampFloat(float v, float lo, float hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
