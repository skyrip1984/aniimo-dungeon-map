package local.aniimo.dungeonmap.mobile;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Pure-Java dynamic dungeon router using primitive-array Dijkstra on the 256x256 walkable grid
 * plus bridge edges (Room_60_001 center gap, 2F stairs).
 *
 * Enforces user rules:
 * - Single-key-only per run (max 1 key room).
 * - Priority: 蓬蓬羊 (raye) -> 1 钥匙房 -> nearby high-EV chests (tide room gated until low tide / key used).
 * - Compares 正门 vs 后门 including outer-island return time to the extraction boat.
 */
final class DynamicRouter {
    static final float PX_PER_SEC = 28.0f;
    static final int ROOM_LOOT_SEC = 28;
    static final int BOSS_FIGHT_SEC = 65;
    static final int EXTRACT_MARGIN_SEC = 45;
    static final int TIDE_OPEN_THRESHOLD_SEC = 90;

    static final class NavRoom {
        final int id;
        final String kind;
        final String label;
        final int node;
        final float x;
        final float y;
        final float lootScore;
        final boolean isTide;
        final int keys;
        final int raye;
        final int rock;

        NavRoom(int id, String kind, String label, int node, float x, float y,
                float lootScore, boolean isTide, int keys, int raye, int rock) {
            this.id = id;
            this.kind = kind;
            this.label = label;
            this.node = node;
            this.x = x;
            this.y = y;
            this.lootScore = lootScore;
            this.isTide = isTide;
            this.keys = keys;
            this.raye = raye;
            this.rock = rock;
        }
    }

    static final class NavGraph {
        final int step;
        final int w;
        final int h;
        final byte[] walkMask;
        final int entNode;
        final int extNode;
        final int frontOuterSec;
        final int backOuterSec;
        final List<NavRoom> rooms;
        // Adjacency list for extra bridge edges (node -> parallel arrays of neighbor & cost)
        final Map<Integer, List<int[]>> bridgeIdx = new HashMap<>();
        final List<Float> bridgeCost = new ArrayList<>();

        NavGraph(int step, int w, int h, byte[] walkMask, int entNode, int extNode,
                 int frontOuterSec, int backOuterSec, List<NavRoom> rooms, List<float[]> bridges) {
            this.step = step;
            this.w = w;
            this.h = h;
            this.walkMask = walkMask;
            this.entNode = entNode;
            this.extNode = extNode;
            this.frontOuterSec = frontOuterSec;
            this.backOuterSec = backOuterSec;
            this.rooms = rooms;
            if (bridges != null) {
                for (float[] b : bridges) {
                    int u = Math.round(b[0]);
                    int v = Math.round(b[1]);
                    float cost = b[2];
                    int cid = bridgeCost.size();
                    bridgeCost.add(cost);
                    bridgeIdx.computeIfAbsent(u, k -> new ArrayList<>()).add(new int[]{v, cid});
                    bridgeIdx.computeIfAbsent(v, k -> new ArrayList<>()).add(new int[]{u, cid});
                }
            }
        }

        boolean isWalkable(int node) {
            if (node < 0 || node >= w * h) return false;
            return ((walkMask[node >> 3] >> (node & 7)) & 1) != 0;
        }

        float nodeX(int node) {
            return (node % w) * step + step * 0.5f;
        }

        float nodeY(int node) {
            return (node / w) * step + step * 0.5f;
        }
    }

    static final class Stop {
        final int roomId;
        final String kind;
        final String label;
        final float x;
        final float y;
        final boolean isTide;

        Stop(int roomId, String kind, String label, float x, float y, boolean isTide) {
            this.roomId = roomId;
            this.kind = kind;
            this.label = label;
            this.x = x;
            this.y = y;
            this.isTide = isTide;
        }
    }

    static final class Plan {
        final float[] points; // flat x,y pairs
        final List<Stop> stops;
        final boolean extracting;
        final String exitLabel;
        final int etaSec;
        final String summary;

        Plan(float[] points, List<Stop> stops, boolean extracting, String exitLabel, int etaSec, String summary) {
            this.points = points;
            this.stops = stops;
            this.extracting = extracting;
            this.exitLabel = exitLabel;
            this.etaSec = etaSec;
            this.summary = summary;
        }
    }

    private static final class DijkstraResult {
        final float[] dist;
        final int[] parent;

        DijkstraResult(float[] dist, int[] parent) {
            this.dist = dist;
            this.parent = parent;
        }
    }

    private final Map<Integer, NavGraph> graphs;

    DynamicRouter(Map<Integer, NavGraph> graphs) {
        this.graphs = graphs;
    }

    static DynamicRouter loadFromStream(InputStream gzStream) throws Exception {
        String jsonStr;
        try (GZIPInputStream in = new GZIPInputStream(gzStream, 16384);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            jsonStr = new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
        JSONObject root = new JSONObject(jsonStr);
        Map<Integer, NavGraph> map = new HashMap<>();
        Iterator<String> keys = root.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            int mid = Integer.parseInt(k);
            JSONObject obj = root.getJSONObject(k);
            int step = obj.getInt("step");
            int w = obj.getInt("w");
            int h = obj.getInt("h");
            byte[] walk = Base64.getDecoder().decode(obj.getString("walk"));
            int entNode = obj.getInt("entNode");
            int extNode = obj.getInt("extNode");
            int frontOuter = obj.optInt("frontOuterSec", 18);
            int backOuter = obj.optInt("backOuterSec", 55);

            List<float[]> bridges = new ArrayList<>();
            JSONArray brArr = obj.optJSONArray("bridges");
            if (brArr != null) {
                for (int i = 0; i < brArr.length(); i++) {
                    JSONArray e = brArr.getJSONArray(i);
                    bridges.add(new float[]{e.getInt(0), e.getInt(1), (float) e.getDouble(2)});
                }
            }
            List<NavRoom> rooms = new ArrayList<>();
            JSONArray rArr = obj.optJSONArray("rooms");
            if (rArr != null) {
                for (int i = 0; i < rArr.length(); i++) {
                    JSONObject r = rArr.getJSONObject(i);
                    rooms.add(new NavRoom(
                            r.getInt("id"),
                            r.optString("kind", ""),
                            r.optString("label", ""),
                            r.getInt("node"),
                            (float) r.getDouble("x"),
                            (float) r.getDouble("y"),
                            (float) r.optDouble("lootScore", 0.0),
                            r.optBoolean("isTide", false),
                            r.optInt("keys", 0),
                            r.optInt("raye", 0),
                            r.optInt("rock", 0)
                    ));
                }
            }
            map.put(mid, new NavGraph(step, w, h, walk, entNode, extNode, frontOuter, backOuter, rooms, bridges));
        }
        return new DynamicRouter(map);
    }

    NavGraph graph(int mapId) {
        return graphs.get(mapId);
    }

    Plan replan(int mapId, float playerX, float playerY, Set<Integer> visitedRoomIds,
                boolean keyUsed, int remainSec, int tideSec, int coins, int coinGoal,
                int outerBackSec, boolean forceExtract) {
        NavGraph g = graphs.get(mapId);
        if (g == null || g.entNode < 0 || g.extNode < 0) return null;

        int start = snapToWalkable(g, playerX, playerY);
        if (start < 0) return null;

        DijkstraResult fromStart = dijkstra(g, start);
        float dEnt = fromStart.dist[g.entNode];
        float dExt = fromStart.dist[g.extNode];
        int frontEta = Float.isFinite(dEnt) ? Math.round(dEnt / PX_PER_SEC) + g.frontOuterSec : 9999;
        int backEta = Float.isFinite(dExt) ? Math.round(dExt / PX_PER_SEC) + outerBackSec : 9999;

        boolean coinFull = (coinGoal > 0 && coins >= coinGoal);
        boolean timeLow = (remainSec > 0 && remainSec <= Math.min(frontEta, backEta) + EXTRACT_MARGIN_SEC);
        if (forceExtract || coinFull || timeLow) {
            boolean useFront = frontEta <= backEta;
            int target = useFront ? g.entNode : g.extNode;
            int eta = useFront ? frontEta : backEta;
            String exitLabel = useFront ? "正门" : "后门";
            String summary = useFront
                    ? ("正门撤离 · 约" + eta + "s")
                    : ("后门撤离 · 含外岛约" + eta + "s");
            List<float[]> rawPts = reconstruct(g, fromStart.parent, start, target);
            List<float[]> simp = rdpSimplify(rawPts, 5f);
            List<Stop> stops = Collections.singletonList(new Stop(
                    useFront ? -1 : -2, useFront ? "entrance" : "exit", exitLabel,
                    g.nodeX(target), g.nodeY(target), false));
            return new Plan(flatten(simp), stops, true, exitLabel, eta, summary);
        }

        // Loot mode: select priority targets
        List<NavRoom> rayeList = new ArrayList<>();
        List<NavRoom> keyList = new ArrayList<>();
        List<NavRoom> chestList = new ArrayList<>();

        for (NavRoom r : g.rooms) {
            if (visitedRoomIds != null && visitedRoomIds.contains(r.id)) continue;
            if (!Float.isFinite(fromStart.dist[r.node])) continue;
            if (r.raye > 0) {
                rayeList.add(r);
            } else if (r.keys > 0) {
                if (!keyUsed) keyList.add(r);
            } else if (r.rock == 0 && r.lootScore > 0f) {
                // Gate S2 tide-flooded room until tide is nearly out OR player already finished key room.
                if (r.isTide && tideSec > TIDE_OPEN_THRESHOLD_SEC && !keyUsed) continue;
                chestList.add(r);
            }
        }

        List<NavRoom> chosen = new ArrayList<>();
        // 1. Must-fight 蓬蓬羊
        rayeList.sort(Comparator.comparingDouble(r -> fromStart.dist[r.node]));
        chosen.addAll(rayeList);

        // 2. Single-key-only: pick nearest unvisited key room if none used yet
        if (!keyUsed && !keyList.isEmpty()) {
            keyList.sort(Comparator.comparingDouble(r -> fromStart.dist[r.node]));
            chosen.add(keyList.get(0));
        }

        // 3. Up to 2 nearby high-EV chest rooms
        chestList.sort((a, b) -> {
            float sa = a.lootScore * 280f - fromStart.dist[a.node];
            float sb = b.lootScore * 280f - fromStart.dist[b.node];
            return Float.compare(sb, sa);
        });
        int extraAdded = 0;
        for (NavRoom c : chestList) {
            if (extraAdded >= 2) break;
            chosen.add(c);
            extraAdded++;
        }

        if (chosen.isEmpty()) {
            boolean useFront = frontEta <= backEta;
            int target = useFront ? g.entNode : g.extNode;
            int eta = useFront ? frontEta : backEta;
            String exitLabel = useFront ? "正门" : "后门";
            List<float[]> simp = rdpSimplify(reconstruct(g, fromStart.parent, start, target), 5f);
            List<Stop> stops = Collections.singletonList(new Stop(
                    useFront ? -1 : -2, useFront ? "entrance" : "exit", exitLabel,
                    g.nodeX(target), g.nodeY(target), false));
            return new Plan(flatten(simp), stops, true, exitLabel, eta, exitLabel + "撤离 · 约" + eta + "s");
        }

        // Order chosen targets greedily (respecting tide room last when possible) & trim for time budget.
        while (true) {
            OrderedRoute ordered = buildOrderedRoute(g, start, fromStart, chosen, outerBackSec);
            if (remainSec <= 0 || ordered.totalSec + EXTRACT_MARGIN_SEC <= remainSec || chosen.size() == 1) {
                if (remainSec > 0 && ordered.totalSec + EXTRACT_MARGIN_SEC > remainSec) {
                    // Even 1 room doesn't fit safely: switch straight to extraction!
                    boolean useFront = frontEta <= backEta;
                    int target = useFront ? g.entNode : g.extNode;
                    int eta = useFront ? frontEta : backEta;
                    String exitLabel = useFront ? "正门" : "后门";
                    List<float[]> simp = rdpSimplify(reconstruct(g, fromStart.parent, start, target), 5f);
                    List<Stop> stops = Collections.singletonList(new Stop(
                            useFront ? -1 : -2, useFront ? "entrance" : "exit", exitLabel,
                            g.nodeX(target), g.nodeY(target), false));
                    return new Plan(flatten(simp), stops, true, exitLabel, eta,
                            "时间紧 · " + exitLabel + "撤离约" + eta + "s");
                }
                List<Stop> stops = new ArrayList<>(ordered.order.size() + 1);
                for (NavRoom r : ordered.order) {
                    stops.add(new Stop(r.id, r.kind, r.label, r.x, r.y, r.isTide));
                }
                boolean useFront = ordered.useFront;
                String exitLabel = useFront ? "正门" : "后门";
                int exitNode = useFront ? g.entNode : g.extNode;
                stops.add(new Stop(useFront ? -1 : -2, useFront ? "entrance" : "exit", exitLabel,
                        g.nodeX(exitNode), g.nodeY(exitNode), false));
                String summary = "往" + ordered.order.get(0).label + " · 预估" + ordered.totalSec + "s/" + exitLabel;
                return new Plan(flatten(ordered.polyline), stops, false, exitLabel, ordered.totalSec, summary);
            }
            // Drop the last optional chest room first, then key room if really tight.
            int dropIdx = -1;
            for (int i = chosen.size() - 1; i >= 0; i--) {
                if ("chest".equals(chosen.get(i).kind)) {
                    dropIdx = i;
                    break;
                }
            }
            if (dropIdx < 0) dropIdx = chosen.size() - 1;
            chosen.remove(dropIdx);
        }
    }

    private static final class OrderedRoute {
        final List<NavRoom> order;
        final List<float[]> polyline;
        final boolean useFront;
        final int totalSec;

        OrderedRoute(List<NavRoom> order, List<float[]> polyline, boolean useFront, int totalSec) {
            this.order = order;
            this.polyline = polyline;
            this.useFront = useFront;
            this.totalSec = totalSec;
        }
    }

    private static OrderedRoute buildOrderedRoute(NavGraph g, int start, DijkstraResult fromStart,
                                                  List<NavRoom> targets, int outerBackSec) {
        List<NavRoom> remaining = new ArrayList<>(targets);
        List<NavRoom> order = new ArrayList<>(targets.size());
        List<float[]> poly = new ArrayList<>();
        poly.add(new float[]{g.nodeX(start), g.nodeY(start)});

        int curNode = start;
        DijkstraResult curRes = fromStart;
        float walkPx = 0f;
        int actionSec = 0;

        while (!remaining.isEmpty()) {
            boolean hasNonTide = false;
            for (NavRoom r : remaining) {
                if (!r.isTide) {
                    hasNonTide = true;
                    break;
                }
            }
            NavRoom best = null;
            float bestCost = Float.POSITIVE_INFINITY;
            for (NavRoom r : remaining) {
                if (hasNonTide && r.isTide) continue; // defer tide room after non-tide rooms
                float d = curRes.dist[r.node];
                if (d < bestCost) {
                    bestCost = d;
                    best = r;
                }
            }
            if (best == null) break;
            remaining.remove(best);
            order.add(best);
            walkPx += bestCost;
            actionSec += (best.raye > 0 || best.rock > 0) ? BOSS_FIGHT_SEC : ROOM_LOOT_SEC;
            appendPath(poly, rdpSimplify(reconstruct(g, curRes.parent, curNode, best.node), 5f));
            curNode = best.node;
            curRes = dijkstra(g, curNode);
        }

        float dEnt = curRes.dist[g.entNode];
        float dExt = curRes.dist[g.extNode];
        float frontFinishSec = Float.isFinite(dEnt) ? dEnt / PX_PER_SEC + g.frontOuterSec : 99999f;
        float backFinishSec = Float.isFinite(dExt) ? dExt / PX_PER_SEC + outerBackSec : 99999f;
        boolean useFront = frontFinishSec <= backFinishSec;
        int exitNode = useFront ? g.entNode : g.extNode;
        float exitWalkSec = useFront ? frontFinishSec : backFinishSec;
        appendPath(poly, rdpSimplify(reconstruct(g, curRes.parent, curNode, exitNode), 5f));

        int totalSec = Math.round(walkPx / PX_PER_SEC + exitWalkSec) + actionSec;
        return new OrderedRoute(order, poly, useFront, totalSec);
    }

    private static void appendPath(List<float[]> dst, List<float[]> seg) {
        for (int i = 0; i < seg.size(); i++) {
            float[] pt = seg.get(i);
            if (!dst.isEmpty() && i == 0) {
                float[] last = dst.get(dst.size() - 1);
                if (Math.abs(last[0] - pt[0]) < 0.5f && Math.abs(last[1] - pt[1]) < 0.5f) {
                    continue;
                }
            }
            dst.add(pt);
        }
    }

    static int snapToWalkable(NavGraph g, float x, float y) {
        int gx = Math.round((x - g.step * 0.5f) / g.step);
        int gy = Math.round((y - g.step * 0.5f) / g.step);
        gx = Math.max(0, Math.min(g.w - 1, gx));
        gy = Math.max(0, Math.min(g.h - 1, gy));
        int direct = gy * g.w + gx;
        if (g.isWalkable(direct)) return direct;

        for (int rad = 1; rad <= 20; rad++) {
            int best = -1;
            float bestD2 = Float.POSITIVE_INFINITY;
            for (int dy = -rad; dy <= rad; dy++) {
                int ny = gy + dy;
                if (ny < 0 || ny >= g.h) continue;
                for (int dx = -rad; dx <= rad; dx++) {
                    if (Math.abs(dx) != rad && Math.abs(dy) != rad) continue;
                    int nx = gx + dx;
                    if (nx < 0 || nx >= g.w) continue;
                    int idx = ny * g.w + nx;
                    if (!g.isWalkable(idx)) continue;
                    float px = g.nodeX(idx) - x;
                    float py = g.nodeY(idx) - y;
                    float d2 = px * px + py * py;
                    if (d2 < bestD2) {
                        bestD2 = d2;
                        best = idx;
                    }
                }
            }
            if (best >= 0) return best;
        }
        return -1;
    }

    private static DijkstraResult dijkstra(NavGraph g, int start) {
        int total = g.w * g.h;
        float[] dist = new float[total];
        int[] parent = new int[total];
        Arrays.fill(dist, Float.POSITIVE_INFINITY);
        Arrays.fill(parent, -1);
        dist[start] = 0f;

        // Compact primitive binary min-heap
        int[] heapNode = new int[1024];
        float[] heapCost = new float[1024];
        int heapSize = 0;

        heapNode[heapSize] = start;
        heapCost[heapSize] = 0f;
        heapSize++;

        float diag = (float) (g.step * Math.sqrt(2.0));
        float ortho = g.step;

        while (heapSize > 0) {
            int u = heapNode[0];
            float cost = heapCost[0];
            heapSize--;
            if (heapSize > 0) {
                int ln = heapNode[heapSize];
                float lc = heapCost[heapSize];
                int i = 0;
                while (true) {
                    int l = (i << 1) + 1;
                    int r = l + 1;
                    if (l >= heapSize) break;
                    int c = (r < heapSize && heapCost[r] < heapCost[l]) ? r : l;
                    if (lc <= heapCost[c]) break;
                    heapNode[i] = heapNode[c];
                    heapCost[i] = heapCost[c];
                    i = c;
                }
                heapNode[i] = ln;
                heapCost[i] = lc;
            }
            if (cost > dist[u]) continue;

            int ux = u % g.w;
            int uy = u / g.w;
            for (int dy = -1; dy <= 1; dy++) {
                int ny = uy + dy;
                if (ny < 0 || ny >= g.h) continue;
                for (int dx = -1; dx <= 1; dx++) {
                    if (dx == 0 && dy == 0) continue;
                    int nx = ux + dx;
                    if (nx < 0 || nx >= g.w) continue;
                    int v = ny * g.w + nx;
                    if (!g.isWalkable(v)) continue;
                    if (dx != 0 && dy != 0) {
                        if (!g.isWalkable(uy * g.w + nx) || !g.isWalkable(ny * g.w + ux)) continue;
                    }
                    float nc = cost + ((dx != 0 && dy != 0) ? diag : ortho);
                    if (nc < dist[v]) {
                        dist[v] = nc;
                        parent[v] = u;
                        if (heapSize >= heapNode.length) {
                            heapNode = Arrays.copyOf(heapNode, heapNode.length * 2);
                            heapCost = Arrays.copyOf(heapCost, heapCost.length * 2);
                        }
                        int i = heapSize++;
                        while (i > 0) {
                            int p = (i - 1) >> 1;
                            if (heapCost[p] <= nc) break;
                            heapNode[i] = heapNode[p];
                            heapCost[i] = heapCost[p];
                            i = p;
                        }
                        heapNode[i] = v;
                        heapCost[i] = nc;
                    }
                }
            }
            List<int[]> bridges = g.bridgeIdx.get(u);
            if (bridges != null) {
                for (int[] br : bridges) {
                    int v = br[0];
                    float nc = cost + g.bridgeCost.get(br[1]);
                    if (nc < dist[v]) {
                        dist[v] = nc;
                        parent[v] = u;
                        if (heapSize >= heapNode.length) {
                            heapNode = Arrays.copyOf(heapNode, heapNode.length * 2);
                            heapCost = Arrays.copyOf(heapCost, heapCost.length * 2);
                        }
                        int i = heapSize++;
                        while (i > 0) {
                            int p = (i - 1) >> 1;
                            if (heapCost[p] <= nc) break;
                            heapNode[i] = heapNode[p];
                            heapCost[i] = heapCost[p];
                            i = p;
                        }
                        heapNode[i] = v;
                        heapCost[i] = nc;
                    }
                }
            }
        }
        return new DijkstraResult(dist, parent);
    }

    private static List<float[]> reconstruct(NavGraph g, int[] parent, int start, int end) {
        List<float[]> rev = new ArrayList<>();
        int cur = end;
        int guard = g.w * g.h + 1;
        while (cur >= 0 && guard-- > 0) {
            rev.add(new float[]{g.nodeX(cur), g.nodeY(cur)});
            if (cur == start) break;
            cur = parent[cur];
        }
        Collections.reverse(rev);
        return rev;
    }

    static List<float[]> rdpSimplify(List<float[]> pts, float eps) {
        if (pts.size() <= 2) return pts;
        float[] a = pts.get(0);
        float[] b = pts.get(pts.size() - 1);
        float dx = b[0] - a[0];
        float dy = b[1] - a[1];
        float norm = (float) Math.hypot(dx, dy);
        float maxD = -1f;
        int maxI = 0;
        for (int i = 1; i < pts.size() - 1; i++) {
            float[] p = pts.get(i);
            float d = norm < 1e-5f
                    ? (float) Math.hypot(p[0] - a[0], p[1] - a[1])
                    : Math.abs(dy * p[0] - dx * p[1] + b[0] * a[1] - b[1] * a[0]) / norm;
            if (d > maxD) {
                maxD = d;
                maxI = i;
            }
        }
        if (maxD > eps) {
            List<float[]> left = rdpSimplify(pts.subList(0, maxI + 1), eps);
            List<float[]> right = rdpSimplify(pts.subList(maxI, pts.size()), eps);
            List<float[]> merged = new ArrayList<>(left.size() + right.size() - 1);
            merged.addAll(left.subList(0, left.size() - 1));
            merged.addAll(right);
            return merged;
        }
        List<float[]> out = new ArrayList<>(2);
        out.add(a);
        out.add(b);
        return out;
    }

    private static float[] flatten(List<float[]> pts) {
        float[] out = new float[pts.size() * 2];
        for (int i = 0; i < pts.size(); i++) {
            out[i * 2] = pts.get(i)[0];
            out[i * 2 + 1] = pts.get(i)[1];
        }
        return out;
    }
}
