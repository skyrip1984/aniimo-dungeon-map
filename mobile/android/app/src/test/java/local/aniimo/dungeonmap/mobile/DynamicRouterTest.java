package local.aniimo.dungeonmap.mobile;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.Assert.*;

public final class DynamicRouterTest {
    private static DynamicRouter.NavGraph buildLineGraph() {
        int step = 8, w = 64, h = 64;
        byte[] walk = new byte[(w * h + 7) / 8];
        // Walkable horizontal corridor along y=10 from x=2..60
        for (int x = 2; x <= 60; x++) {
            int idx = 10 * w + x;
            walk[idx >> 3] |= (byte) (1 << (idx & 7));
        }
        int ent = 10 * w + 4;
        int ext = 10 * w + 58;
        List<DynamicRouter.NavRoom> rooms = Arrays.asList(
                new DynamicRouter.NavRoom(1, "key", "钥匙房(1)", 10 * w + 18, 18 * 8 + 4, 10 * 8 + 4, 5.0f, false, 1, 0, 0),
                new DynamicRouter.NavRoom(2, "key", "钥匙房(2)", 10 * w + 32, 32 * 8 + 4, 10 * 8 + 4, 5.0f, false, 1, 0, 0),
                new DynamicRouter.NavRoom(3, "chest", "退潮箱房(3)", 10 * w + 46, 46 * 8 + 4, 10 * 8 + 4, 6.0f, true, 0, 0, 0)
        );
        return new DynamicRouter.NavGraph(step, w, h, walk, ent, ext, 18, 55, rooms, Collections.emptyList());
    }

    @Test
    public void enforcesSingleKeyAndGatesTideRoom() {
        Map<Integer, DynamicRouter.NavGraph> maps = new HashMap<>();
        maps.put(20080, buildLineGraph());
        DynamicRouter router = new DynamicRouter(maps);

        // Fresh run with high tide (tideSec=300): only 1 key room selected, tide room skipped.
        DynamicRouter.Plan p1 = router.replan(
                20080, 4 * 8 + 4, 10 * 8 + 4, Collections.emptySet(),
                false, 800, 300, 0, 300000, 55, false);
        assertNotNull(p1);
        assertFalse(p1.extracting);
        long keyStops = p1.stops.stream().filter(s -> "key".equals(s.kind)).count();
        assertEquals(1, keyStops);
        assertTrue(p1.stops.stream().noneMatch(s -> s.isTide));

        // After keyUsed=true: no second key room added, tide room becomes eligible!
        Set<Integer> visited = new HashSet<>(Collections.singletonList(1));
        DynamicRouter.Plan p2 = router.replan(
                20080, 18 * 8 + 4, 10 * 8 + 4, visited,
                true, 600, 200, 100000, 300000, 55, false);
        assertNotNull(p2);
        assertTrue(p2.stops.stream().noneMatch(s -> "key".equals(s.kind)));
        assertTrue(p2.stops.stream().anyMatch(s -> s.isTide));
    }

    @Test
    public void triggersExtractionAndFactorsOuterIslandBackDoorPenalty() {
        Map<Integer, DynamicRouter.NavGraph> maps = new HashMap<>();
        maps.put(20080, buildLineGraph());
        DynamicRouter router = new DynamicRouter(maps);

        // Player at x=34 (slightly closer to back door inside dungeon: 24*8=192px vs front 30*8=240px),
        // but outerBackSec=90s makes front door much faster!
        DynamicRouter.Plan extract = router.replan(
                20080, 34 * 8 + 4, 10 * 8 + 4, Collections.emptySet(),
                true, 500, 100, 300000, 300000, 90, false);
        assertNotNull(extract);
        assertTrue(extract.extracting);
        assertEquals("正门", extract.exitLabel);

        // With tiny outerBackSec=5s, back door wins!
        DynamicRouter.Plan extractBack = router.replan(
                20080, 34 * 8 + 4, 10 * 8 + 4, Collections.emptySet(),
                true, 500, 100, 300000, 300000, 5, false);
        assertNotNull(extractBack);
        assertTrue(extractBack.extracting);
        assertEquals("后门", extractBack.exitLabel);
    }

    @Test
    public void traversesBridgeEdgeAcrossWallGap() {
        int step = 8, w = 32, h = 32;
        byte[] walk = new byte[(w * h + 7) / 8];
        // Two disconnected rooms separated by wall at x=10
        int a = 10 * w + 9;
        int b = 10 * w + 11;
        walk[a >> 3] |= (byte) (1 << (a & 7));
        walk[b >> 3] |= (byte) (1 << (b & 7));
        List<float[]> bridges = Collections.singletonList(new float[]{a, b, 20f});
        // Set frontOuterSec higher than backOuterSec so the router MUST cross the bridge a -> b!
        DynamicRouter.NavGraph g = new DynamicRouter.NavGraph(
                step, w, h, walk, a, b, 60, 5, Collections.emptyList(), bridges);
        Map<Integer, DynamicRouter.NavGraph> maps = new HashMap<>();
        maps.put(20031, g);
        DynamicRouter router = new DynamicRouter(maps);

        DynamicRouter.Plan p = router.replan(
                20031, g.nodeX(a), g.nodeY(a), Collections.emptySet(),
                false, 15, 0, 0, 300000, 5, true);
        assertNotNull(p);
        assertTrue(p.extracting);
        assertEquals("后门", p.exitLabel);
        assertTrue(p.points.length >= 4);
        assertEquals(g.nodeX(b), p.points[p.points.length - 2], 0.1f);
        assertEquals(g.nodeY(b), p.points[p.points.length - 1], 0.1f);
    }
}
