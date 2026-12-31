package local.aniimo.dungeonmap.mobile;

import org.junit.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.Assert.*;

public final class HudReaderTest {
    private static final Map<Character, String[]> GLYPHS = new HashMap<>();
    static {
        GLYPHS.put('0', new String[]{
            "..####..", ".######.", "##...###", "##....##", "##....##", "##....##",
            "##....##", "##....##", "##....##", "###...##", ".######.", "..####.."
        });
        GLYPHS.put('1', new String[]{
            "...###..", "..####..", ".#####..", "...###..", "...###..", "...###..",
            "...###..", "...###..", "...###..", "...###..", ".#######", ".#######"
        });
        GLYPHS.put('4', new String[]{
            "....###.", "...####.", "...####.", "..##.##.", ".##..##.", "##...##.",
            "########", "########", ".....##.", ".....##.", ".....##.", ".....##."
        });
        GLYPHS.put('6', new String[]{
            "..#####.", ".######.", "###.....", "##......", "######..", "#######.",
            "##...###", "##....##", "##....##", "###..###", ".######.", "..####.."
        });
        GLYPHS.put('2', new String[]{
            ".#####..", "#######.", "##...###", ".....###", ".....##.", "....###.",
            "...###..", "..###...", ".###....", "###.....", "########", "########"
        });
        GLYPHS.put(':', new String[]{
            "........", "........", "...##...", "...##...", "........", "........",
            "........", "........", "...##...", "...##...", "........", "........"
        });
        GLYPHS.put('/', new String[]{
            "......##", ".....###", ".....##.", "....###.", "....##..", "...###..",
            "...##...", "..###...", "..##....", ".###....", ".##.....", "##......"
        });
    }

    private static int[] renderText(String text, int scale, int pad) {
        int cw = HudReader.GW * scale;
        int ch = HudReader.GH * scale;
        int gap = 2 * scale;
        int w = pad * 2 + text.length() * (cw + gap);
        int h = pad * 2 + ch;
        int[] argb = new int[w * h];
        for (int i = 0; i < text.length(); i++) {
            String[] rows = GLYPHS.get(text.charAt(i));
            if (rows == null) continue;
            int ox = pad + i * (cw + gap);
            for (int y = 0; y < HudReader.GH; y++) {
                for (int x = 0; x < HudReader.GW; x++) {
                    if (rows[y].charAt(x) == '#') {
                        for (int sy = 0; sy < scale; sy++) {
                            for (int sx = 0; sx < scale; sx++) {
                                argb[(pad + y * scale + sy) * w + ox + x * scale + sx] = 0xffffffff;
                            }
                        }
                    }
                }
            }
        }
        return new int[]{w, h};
    }

    private static int[] renderPixels(String text, int scale, int pad) {
        int cw = HudReader.GW * scale;
        int ch = HudReader.GH * scale;
        int gap = 2 * scale;
        int w = pad * 2 + text.length() * (cw + gap);
        int h = pad * 2 + ch;
        int[] argb = new int[w * h];
        for (int i = 0; i < text.length(); i++) {
            String[] rows = GLYPHS.get(text.charAt(i));
            if (rows == null) continue;
            int ox = pad + i * (cw + gap);
            for (int y = 0; y < HudReader.GH; y++) {
                for (int x = 0; x < HudReader.GW; x++) {
                    if (rows[y].charAt(x) == '#') {
                        for (int sy = 0; sy < scale; sy++) {
                            for (int sx = 0; sx < scale; sx++) {
                                argb[(pad + y * scale + sy) * w + ox + x * scale + sx] = 0xffffffff;
                            }
                        }
                    }
                }
            }
        }
        return argb;
    }

    @Test
    public void parsesRenderedClockAndCoins() {
        int[] dim1 = renderText("14:26", 2, 4);
        int[] px1 = renderPixels("14:26", 2, 4);
        String s1 = HudReader.readStrip(px1, dim1[0], dim1[1], 0, 0, dim1[0], dim1[1]);
        assertEquals(14 * 60 + 26, HudReader.parseClock(s1, 900));

        assertEquals(7 * 60 + 27, HudReader.parseClock("7:27", 600));
        assertEquals(-1, HudReader.parseClock("0:00", 900));
        assertEquals(-1, HudReader.parseClock("00:00", 900));
        assertEquals(-1, HudReader.parseClock("99:99", 900));

        int[] coins = HudReader.parseCoins("120000/300000");
        assertEquals(120000, coins[0]);
        assertEquals(300000, coins[1]);
    }
}
