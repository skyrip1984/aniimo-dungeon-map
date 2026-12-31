package local.aniimo.dungeonmap.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class MapRepository {
    static final String[] GRID_CELLS = {"左上", "上", "右上", "左", "中", "右", "左下", "下", "右下"};

    static final class Pin {
        final String category, icon;
        final float x, y;
        final boolean nightmare, chaos, supplement;
        final int floor;

        Pin(JSONObject p, JSONObject icons) throws Exception {
            category = p.getString("category");
            icon = icons.getJSONObject(p.getString("iconKey")).getString("image");
            JSONArray xy = p.getJSONArray("pixel");
            x = (float) xy.getDouble(0);
            y = (float) xy.getDouble(1);
            JSONArray ds = p.getJSONArray("difficultyCandidates");
            boolean n = false, c = false;
            for (int i = 0; i < ds.length(); i++) {
                n |= ds.getInt(i) == 5;
                c |= ds.getInt(i) == 6;
            }
            nightmare = n;
            chaos = c;
            supplement = "template_supplement".equals(p.optString("provenance"));
            floor = p.optInt("floor", 1);
        }
    }

    static final class RouteStop {
        final String kind, label;
        final float x, y;
        final boolean isTide;

        RouteStop(JSONObject obj) throws Exception {
            kind = obj.optString("kind", "");
            label = obj.optString("label", "");
            JSONArray px = obj.getJSONArray("pixel");
            x = (float) px.getDouble(0);
            y = (float) px.getDouble(1);
            isTide = obj.optBoolean("isTide", false);
        }
    }

    static final class Route {
        final String id, name, shortName;
        final int color;
        final float[] points;
        final List<RouteStop> stops;

        Route(JSONObject obj) throws Exception {
            id = obj.optString("id", "");
            name = obj.optString("name", "");
            shortName = obj.optString("shortName", "路线");
            int parsedColor = 0xff4de8f5;
            try {
                String hex = obj.optString("color", "#4de8f5");
                if (!hex.isEmpty()) parsedColor = Color.parseColor(hex);
            } catch (IllegalArgumentException ignored) {
            }
            color = parsedColor;
            points = readFlatPoints(obj.optJSONArray("points"));
            ArrayList<RouteStop> list = new ArrayList<>();
            JSONArray stopArr = obj.optJSONArray("stops");
            if (stopArr != null) {
                for (int i = 0; i < stopArr.length(); i++) {
                    list.add(new RouteStop(stopArr.getJSONObject(i)));
                }
            }
            stops = Collections.unmodifiableList(list);
        }
    }

    static final class RouteSet {
        final List<Route> routes;

        static final RouteSet EMPTY = new RouteSet(Collections.emptyList());

        RouteSet(List<Route> routes) {
            this.routes = Collections.unmodifiableList(routes);
        }

        Route get(int index) {
            if (routes.isEmpty()) return null;
            return routes.get(Math.max(0, Math.min(routes.size() - 1, index)));
        }

        int count() {
            return routes.size();
        }

        static RouteSet parse(JSONArray arr) throws Exception {
            if (arr == null || arr.length() == 0) return EMPTY;
            ArrayList<Route> list = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj != null) list.add(new Route(obj));
            }
            return new RouteSet(list);
        }
    }

    static final class Dungeon {
        final int id, width, height, entranceCell;
        final float entranceX, entranceY, exitX, exitY;
        final float[] bounds, viewBounds;
        final String image, wireImage, displayName;
        final float boatX, boatY;
        final List<Pin> pins;
        final RouteSet routes;
        final boolean outerIsland;

        Dungeon(JSONObject m, JSONObject icons, RouteSet routes) throws Exception {
            this(m, icons, routes, false);
        }

        Dungeon(JSONObject m, JSONObject icons, RouteSet routes, boolean isOuter) throws Exception {
            outerIsland = isOuter;
            id = m.getInt("id");
            displayName = m.optString("name", "");
            image = m.getString("image");
            wireImage = m.optString("wireImage", image);
            width = m.getJSONArray("size").getInt(0);
            height = m.getJSONArray("size").getInt(1);
            bounds = new float[4];
            for (int i = 0; i < 4; i++) bounds[i] = (float) m.getJSONArray("bounds").getDouble(i);
            JSONArray vb = m.optJSONArray("viewBounds");
            viewBounds = new float[4];
            for (int i = 0; i < 4; i++) {
                viewBounds[i] = (vb != null && vb.length() == 4) ? (float) vb.getDouble(i) : bounds[i];
            }
            JSONObject g = m.optJSONObject("portalGeometry");
            if (g != null) {
                JSONArray a = g.getJSONArray("entrance"), b = g.getJSONArray("exit");
                entranceX = (float) a.getDouble(0);
                entranceY = (float) a.getDouble(1);
                exitX = (float) b.getDouble(0);
                exitY = (float) b.getDouble(1);
            } else {
                entranceX = width * 0.5f;
                entranceY = height * 0.5f;
                exitX = entranceX;
                exitY = entranceY;
            }
            JSONArray bp = m.optJSONArray("boatPixel");
            if (bp != null && bp.length() >= 2) {
                boatX = (float) bp.getDouble(0);
                boatY = (float) bp.getDouble(1);
            } else {
                boatX = Float.NaN;
                boatY = Float.NaN;
            }
            if (isOuter) {
                entranceCell = 4;
            } else {
                float fx = (entranceX - bounds[0]) / Math.max(1f, bounds[2] - bounds[0]);
                float fy = (entranceY - bounds[1]) / Math.max(1f, bounds[3] - bounds[1]);
                int col = fx < (1f / 3f) ? 0 : (fx > (2f / 3f) ? 2 : 1);
                int row = fy < (1f / 3f) ? 0 : (fy > (2f / 3f) ? 2 : 1);
                entranceCell = row * 3 + col;
            }
            ArrayList<Pin> ps = new ArrayList<>();
            JSONArray p = m.getJSONArray("pins");
            for (int i = 0; i < p.length(); i++) ps.add(new Pin(p.getJSONObject(i), icons));
            ps.sort((p1, p2) -> Boolean.compare(p2.category.startsWith("chest_"), p1.category.startsWith("chest_")));
            pins = Collections.unmodifiableList(ps);
            this.routes = routes == null ? RouteSet.EMPTY : routes;
        }

        boolean isS2() {
            return !outerIsland && id >= 20071;
        }

        String label() {
            if (outerIsland) return "外岛 · " + (displayName.isEmpty() ? String.valueOf(id) : displayName);
            return "地宫 " + id + (isS2() ? " [S2]" : "") + " · 入口" + GRID_CELLS[entranceCell];
        }
    }

    private static float[] readFlatPoints(JSONArray arr) throws Exception {
        if (arr == null) return new float[0];
        float[] flat = new float[arr.length() * 2];
        for (int i = 0; i < arr.length(); i++) {
            JSONArray pt = arr.getJSONArray(i);
            flat[i * 2] = (float) pt.getDouble(0);
            flat[i * 2 + 1] = (float) pt.getDouble(1);
        }
        return flat;
    }

    static final int OUTER_ISLAND_ID = 3005;
    static final int BOAT_COLOR = 0xff4df5b8;
    static final String BOAT_ICON = "icons/Img_Map_Mark_GrabEgg_Extraction.png";
    static final String ENTRANCE_ICON = "icons/Img_Map_Mark_Uderground_Front_Door.png";
    static final String EXIT_ICON = "icons/Img_Map_Mark_Uderground_Begin.png";
    static final int ENTRANCE_COLOR = 0xffffc24d;
    static final int EXIT_COLOR = 0xff5cc8ff;

    static boolean isOuterIslandId(int id) {
        return id == OUTER_ISLAND_ID || (id >= 41011 && id <= 41015);
    }

    private static MapRepository instance;
    final List<Dungeon> maps;
    final List<Dungeon> outerIslands;
    final Map<String, Bitmap> icons = new HashMap<>();

    Bitmap entranceIcon() {
        return icons.get(ENTRANCE_ICON);
    }

    Bitmap exitIcon() {
        return icons.get(EXIT_ICON);
    }

    Bitmap boatIcon() {
        return icons.get(BOAT_ICON);
    }
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> cache = new LruCache<>(48 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap b) {
            return b.getByteCount();
        }
    };

    static synchronized MapRepository get(Context c) {
        if (instance == null) instance = new MapRepository(c.getApplicationContext());
        return instance;
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("mobile-map-v1", Context.MODE_PRIVATE);
    }

    private static String readAsset(Context c, String path) throws Exception {
        try (InputStream in = c.getAssets().open(path);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
            return out.toString("UTF-8");
        }
    }

    private MapRepository(Context c) {
        context = c;
        try {
            JSONObject root = new JSONObject(readAsset(c, "generated/maps.json"));
            JSONObject assets = root.getJSONObject("icons").getJSONObject("assets");
            JSONObject routesRoot;
            try {
                routesRoot = new JSONObject(readAsset(c, "generated/routes.json"));
            } catch (Exception ignored) {
                routesRoot = new JSONObject();
            }
            ArrayList<Dungeon> result = new ArrayList<>();
            JSONArray rows = root.getJSONArray("maps");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                String idKey = String.valueOf(row.getInt("id"));
                RouteSet routeSet = RouteSet.parse(routesRoot.optJSONArray(idKey));
                result.add(new Dungeon(row, assets, routeSet));
            }
            maps = Collections.unmodifiableList(result);
            ArrayList<Dungeon> outers = new ArrayList<>();
            JSONArray outerArr = root.optJSONArray("outerIslands");
            if (outerArr != null) {
                for (int i = 0; i < outerArr.length(); i++) {
                    outers.add(new Dungeon(outerArr.getJSONObject(i), assets, RouteSet.EMPTY, true));
                }
            } else {
                JSONObject outerObj = root.optJSONObject("outerIsland");
                if (outerObj != null) outers.add(new Dungeon(outerObj, assets, RouteSet.EMPTY, true));
            }
            outerIslands = Collections.unmodifiableList(outers);
            for (Dungeon map : maps) {
                for (Pin p : map.pins) {
                    if (!icons.containsKey(p.icon)) icons.put(p.icon, decode(p.icon, 1));
                }
            }
            for (Dungeon oi : outerIslands) {
                for (Pin p : oi.pins) {
                    if (!icons.containsKey(p.icon)) icons.put(p.icon, decode(p.icon, 1));
                }
            }
            if (!icons.containsKey(BOAT_ICON)) {
                try {
                    icons.put(BOAT_ICON, decode(BOAT_ICON, 1));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception error) {
            throw new IllegalStateException("离线地图数据无法加载", error);
        }
    }

    Dungeon findById(int id) {
        for (Dungeon oi : outerIslands) if (oi.id == id) return oi;
        if (id == OUTER_ISLAND_ID && !outerIslands.isEmpty()) return outerIslands.get(0);
        for (Dungeon m : maps) if (m.id == id) return m;
        return null;
    }

    Dungeon selected() {
        int id = prefs(context).getInt("map", 20071);
        Dungeon found = findById(id);
        return (found != null && !found.outerIsland) ? found : maps.get(0);
    }

    private Bitmap decode(String image, int sample) throws Exception {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inScaled = false;
        options.inSampleSize = sample;
        try (InputStream in = context.getAssets().open("generated/" + image)) {
            Bitmap b = BitmapFactory.decodeStream(in, null, options);
            if (b == null) throw new IllegalStateException(image);
            return b;
        }
    }

    private Bitmap decodeThumbnail(Dungeon map) throws Exception {
        Bitmap b = decode(map.image, 2);
        int bw = b.getWidth(), bh = b.getHeight();
        float sx = bw / (float) Math.max(1, map.width);
        float sy = bh / (float) Math.max(1, map.height);
        float b0 = map.viewBounds[0], b1 = map.viewBounds[1], b2 = map.viewBounds[2], b3 = map.viewBounds[3];
        float padX = (b2 - b0) * 0.08f;
        float padY = (b3 - b1) * 0.08f;
        int left = Math.max(0, Math.min(bw - 1, Math.floorDiv((int) Math.floor((b0 - padX) * sx), 1)));
        int top = Math.max(0, Math.min(bh - 1, Math.floorDiv((int) Math.floor((b1 - padY) * sy), 1)));
        int right = Math.max(left + 1, Math.min(bw, (int) Math.ceil((b2 + padX) * sx)));
        int bottom = Math.max(top + 1, Math.min(bh, (int) Math.ceil((b3 + padY) * sy)));
        Bitmap cropped = (left == 0 && top == 0 && right == bw && bottom == bh)
            ? b
            : Bitmap.createBitmap(b, left, top, right - left, bottom - top);
        if (cropped != b) b.recycle();
        Bitmap mutable = cropped.isMutable() ? cropped : cropped.copy(Bitmap.Config.ARGB_8888, true);
        if (mutable != cropped) cropped.recycle();

        // Draw large, vivid exit (blue), entrance (gold), and boat (green on outer islands) icons on picker thumbnails
        Canvas canvas = new Canvas(mutable);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        float iconSize = Math.max(map.outerIsland ? 52f : 76f,
                Math.min(mutable.getWidth(), mutable.getHeight()) * (map.outerIsland ? 0.14f : 0.17f));
        float half = iconSize * 0.5f;
        float ex = map.entranceX * sx - left;
        float ey = map.entranceY * sy - top;
        float ox = map.exitX * sx - left;
        float oy = map.exitY * sy - top;

        if (map.outerIsland && !Float.isNaN(map.boatX) && !Float.isNaN(map.boatY)) {
            float bx = map.boatX * sx - left;
            float by = map.boatY * sy - top;
            drawPortalMarker(canvas, p, bx, by, half, mutable.getWidth(), mutable.getHeight(),
                boatIcon(), BOAT_COLOR, 0x554df5b8);
        }
        drawPortalMarker(canvas, p, ox, oy, half, mutable.getWidth(), mutable.getHeight(),
            exitIcon(), EXIT_COLOR, 0x555cc8ff);
        drawPortalMarker(canvas, p, ex, ey, half, mutable.getWidth(), mutable.getHeight(),
            entranceIcon(), ENTRANCE_COLOR, 0x55ffc24d);
        return mutable;
    }

    private static void drawPortalMarker(Canvas c, Paint p, float rawX, float rawY, float half,
                                         int width, int height, Bitmap icon, int ringColor, int haloColor) {
        float cx = Math.max(half + 4f, Math.min(width - half - 4f, rawX));
        float cy = Math.max(half + 4f, Math.min(height - half - 4f, rawY));
        p.setStyle(Paint.Style.FILL);
        p.setColor(haloColor);
        c.drawCircle(cx, cy, half + 8f, p);
        p.setColor(0xe816181d);
        c.drawCircle(cx, cy, half + 2f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(3f, half * 0.10f));
        p.setColor(ringColor);
        c.drawCircle(cx, cy, half + 2f, p);
        p.setStyle(Paint.Style.FILL);
        if (icon != null) {
            float ratio = Math.min((half * 1.9f) / icon.getWidth(), (half * 1.9f) / icon.getHeight());
            float w = icon.getWidth() * ratio, h = icon.getHeight() * ratio;
            c.drawBitmap(icon, null, new RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f), p);
        } else {
            p.setColor(ringColor);
            c.drawCircle(cx, cy, half * 0.7f, p);
        }
    }

    void bitmap(Dungeon map, boolean thumbnail, Consumer<Bitmap> result) {
        bitmap(map, thumbnail, false, result);
    }

    void bitmap(Dungeon map, boolean thumbnail, boolean wireframe, Consumer<Bitmap> result) {
        boolean useWire = wireframe && !thumbnail;
        String path = useWire ? map.wireImage : map.image;
        String key = path + (thumbnail ? ":thumb" : (useWire ? ":wire" : ":full"));
        Bitmap existing = cache.get(key);
        if (existing != null) {
            result.accept(existing);
            return;
        }
        loader.execute(() -> {
            Bitmap b = cache.get(key);
            if (b == null) {
                try {
                    b = thumbnail ? decodeThumbnail(map) : decode(path, 1);
                    cache.put(key, b);
                } catch (Exception ignored) {
                    b = null;
                }
            }
            Bitmap value = b;
            main.post(() -> result.accept(value));
        });
    }
}
