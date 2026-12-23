"""Generate self-contained local web route planner data with:
  - 3 map batches: S1初 (7), S1岩 (5), S2 (10)
  - 3x3 Nine-Grid classification by MAIN ENTRANCE position inside map bounds
  - Passable multi-floor / center wall-gap links (Room_60_001 uses ONLY center gap)
  - Real sandboxLevel chest presets & weights from difficulty.json (Chaos-room)
  - Strict single-key-only 15-minute solo routes (max 1 key room per run)

Priority order:
  1. 蓬蓬羊 Boss 房 (raye_boss) — must fight
  2. 最近/最顺路的 1 个钥匙房 (key_orange) — 每次只带1把钥匙
  3. 周边高期望宝箱房 (weighted expected gold + glass chests)
  4. 岩球郎房 (rock_boss) — after key rooms; optional in Route C
  * 星魔师 (stellarys_boss) is completely ignored (random spawn inside egg nests).
"""
import collections
import json
import math
import shutil
import sys
from pathlib import Path
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / 'scripts'))

from map_common import CATEGORIES, Floor, active_map_ids, display_pins, portal_geometry  # noqa: E402

SOURCE = ROOT / 'exports/grab-eggs-data'
RAW_MAPS = ROOT / 'exports/grab-eggs-dungeons/preview'
CLEAN_MAPS = ROOT / 'mobile/android/app/src/main/assets/generated/maps'
OUT_DIR = ROOT / 'route-planner'

GRID_CELLS = ['左上', '上', '右上', '左', '中', '右', '左下', '下', '右下']
TIDE_PREFABS = {'$Level_Room_30_016.prefab'}


def entrance_grid_cell(ent_px, bounds):
    b0, b1, b2, b3 = bounds
    fx = (ent_px[0] - b0) / max(1.0, b2 - b0)
    fy = (ent_px[1] - b1) / max(1.0, b3 - b1)
    col = 0 if fx < 1.0 / 3.0 else (2 if fx > 2.0 / 3.0 else 1)
    row = 0 if fy < 1.0 / 3.0 else (2 if fy > 2.0 / 3.0 else 1)
    return row * 3 + col


def add_passable_room_links(floor, record, raw_img):
    """Bridge 2F stairs and Room_60_001 center gap ONLY (never impassable corners)."""
    cal = record['calibration']
    floor._searches.clear()

    custom_templates = {
        '$Level_Room_30_004.prefab': ([((-10, -5), (10, -5))], 32),
        # User verified Room_60_001 corners cannot be crossed; only the center gap is passable.
        '$Level_Room_60_001.prefab': ([((0, 18), (0, 10))], 40),
    }
    room60_list = []
    for room in record['rooms']:
        prefab = room['prefab']
        if prefab == '$Level_Room_60_001.prefab':
            room60_list.append(room)
        if prefab not in custom_templates:
            continue
        pairs, max_dist = custom_templates[prefab]
        theta = math.radians(room['yaw'])
        for (x1, z1), (x2, z2) in pairs:
            ends = []
            for lx, lz in ((x1, z1), (x2, z2)):
                wx = room['position'][0] + lx * math.cos(theta) + lz * math.sin(theta)
                wz = room['position'][2] - lx * math.sin(theta) + lz * math.cos(theta)
                px = (wx - cal['worldA'][0]) * cal['scaleX'] + cal['mapA'][0]
                py = -((wz - cal['worldA'][1]) * cal['scaleZ'] + cal['mapA'][1])
                try:
                    ends.append(floor.snap((px, py), max_dist))
                except ValueError:
                    break
            if len(ends) == 2 and ends[0] != ends[1]:
                a, b = ends
                dist = math.dist(floor.pixel(a), floor.pixel(b))
                floor._neighbors[a] += ((b, dist),)
                floor._neighbors[b] += ((a, dist),)

    def inside_room60_forbidden_side(mx, my):
        if not room60_list:
            return False
        wx = (mx - cal['mapA'][0]) / cal['scaleX'] + cal['worldA'][0]
        wz = (-my - cal['mapA'][1]) / cal['scaleZ'] + cal['worldA'][1]
        for room in room60_list:
            dx = wx - room['position'][0]
            dz = wz - room['position'][2]
            theta = math.radians(room['yaw'])
            lx = dx * math.cos(theta) - dz * math.sin(theta)
            lz = dx * math.sin(theta) + dz * math.cos(theta)
            if abs(lx) <= 34.0 and abs(lz) <= 34.0:
                return True
        return False

    # General thin-interior-wall / jump-gap bridge detector (strictly inside alpha >= 180)
    rgba = raw_img.convert('RGBA')
    iw, ih = rgba.size
    px_load = rgba.load()
    step = floor.step
    gw, gh = floor.width, floor.height

    def line_all_opaque(n1, n2):
        x1, y1 = floor.pixel(n1)
        x2, y2 = floor.pixel(n2)
        samples = max(6, int(math.hypot(x2 - x1, y2 - y1) // 2))
        for k in range(samples + 1):
            t = k / samples
            ix = max(0, min(iw - 1, int(round(x1 + (x2 - x1) * t))))
            iy = max(0, min(ih - 1, int(round(y1 + (y2 - y1) * t))))
            if px_load[ix, iy][3] < 180:
                return False
        return True

    def within_hops(src, dst, max_hops=10):
        seen = {src}
        q = collections.deque([(src, 0)])
        while q:
            cur, d = q.popleft()
            if cur == dst:
                return True
            if d >= max_hops:
                continue
            for nxt, _ in floor._neighbors.get(cur, ()):
                if nxt not in seen:
                    seen.add(nxt)
                    q.append((nxt, d + 1))
        return False

    seen_clusters = set()
    added_edges = 0
    for y in range(gh):
        for x in range(gw):
            u = y * gw + x
            if u not in floor.walkable:
                continue
            for dx, dy in ((1, 0), (0, 1)):
                for gap in (2, 3):  # 16px or 24px gap (1 or 2 blocked cells between walkable cells)
                    nx, ny = x + dx * gap, y + dy * gap
                    if nx >= gw or ny >= gh:
                        continue
                    v = ny * gw + nx
                    if v not in floor.walkable:
                        continue
                    # Must actually have blocked wall cell(s) between u and v
                    all_blocked = True
                    for m in range(1, gap):
                        if (y + dy * m) * gw + (x + dx * m) in floor.walkable:
                            all_blocked = False
                            break
                    if not all_blocked:
                        continue
                    cluster = (x // 6, y // 6, dx, dy)
                    if cluster in seen_clusters:
                        continue
                    if not line_all_opaque(u, v):
                        continue
                    if within_hops(u, v, max_hops=10):
                        continue
                    ux, uy = floor.pixel(u)
                    vx, vy = floor.pixel(v)
                    if inside_room60_forbidden_side((ux + vx) * 0.5, (uy + vy) * 0.5):
                        continue
                    seen_clusters.add(cluster)
                    dist = gap * step * 1.35
                    floor._neighbors[u] += ((v, dist),)
                    floor._neighbors[v] += ((u, dist),)
                    added_edges += 1
                    break

    floor._searches.clear()
    return added_edges


def rdp_simplify(points, eps=5.0):
    """Ramer-Douglas-Peucker polyline simplification for clean editable vertices."""
    if len(points) <= 2:
        return points
    x1, y1 = points[0]
    x2, y2 = points[-1]
    dx, dy = x2 - x1, y2 - y1
    norm = math.hypot(dx, dy)
    max_d = -1.0
    max_i = 0
    for i in range(1, len(points) - 1):
        px, py = points[i]
        if norm < 1e-6:
            d = math.hypot(px - x1, py - y1)
        else:
            d = abs(dy * px - dx * py + x2 * y1 - y2 * x1) / norm
        if d > max_d:
            max_d = d
            max_i = i
    if max_d > eps:
        left = rdp_simplify(points[:max_i + 1], eps)
        right = rdp_simplify(points[max_i:], eps)
        return left[:-1] + right
    return [points[0], points[-1]]


def safe_snap(floor, pixel):
    for max_d in (56, 96, 160, 260):
        try:
            return floor.snap(pixel, max_d)
        except ValueError:
            continue
    px, py = pixel
    return min(floor.walkable, key=lambda n: math.dist((px, py), floor.pixel(n)))


def reconstruct_path(floor, start_node, end_node):
    if start_node == end_node:
        return [floor.pixel(start_node)], 0.0
    dists, parents = floor.distances(start_node)
    if end_node not in dists:
        return None, math.inf
    cur = end_node
    rev = [cur]
    while cur != start_node:
        cur = parents[cur]
        rev.append(cur)
    rev.reverse()
    return [floor.pixel(n) for n in rev], dists[end_node]


def solve_open_tsp(start_node, end_node, stops, dist_fn):
    """Exact Held-Karp DP for <=11 stops with tide-room second-half ordering; greedy+2-opt fallback."""
    n = len(stops)
    if n == 0:
        d = dist_fn(start_node, end_node)
        return [], d
    nodes = [s['node'] for s in stops]
    tide_flags = [bool(s.get('isTide')) for s in stops]
    pre_mask = 0
    for i, s in enumerate(stops):
        if s.get('keys', 0) > 0:
            pre_mask |= (1 << i)
    if pre_mask == 0 and any(tide_flags):
        for i in range(n):
            if not tide_flags[i]:
                pre_mask |= (1 << i)
    if n <= 11:
        size = 1 << n
        dp = {}
        prev = {}
        for i in range(n):
            if tide_flags[i] and pre_mask != 0:
                continue
            d = dist_fn(start_node, nodes[i])
            if math.isfinite(d):
                dp[(1 << i, i)] = d
        for mask in range(1, size):
            for i in range(n):
                if not (mask & (1 << i)) or (mask, i) not in dp:
                    continue
                cur_d = dp[(mask, i)]
                for j in range(n):
                    if mask & (1 << j):
                        continue
                    if tide_flags[j] and (mask & pre_mask) != pre_mask:
                        continue
                    step = dist_fn(nodes[i], nodes[j])
                    if not math.isfinite(step):
                        continue
                    nm = mask | (1 << j)
                    nd = cur_d + step
                    if nd < dp.get((nm, j), math.inf):
                        dp[(nm, j)] = nd
                        prev[(nm, j)] = i
        full = size - 1
        best_i = -1
        best_total = math.inf
        for i in range(n):
            if (full, i) not in dp:
                continue
            tail = dist_fn(nodes[i], end_node)
            if dp[(full, i)] + tail < best_total:
                best_total = dp[(full, i)] + tail
                best_i = i
        if best_i >= 0:
            order = []
            mask, cur = full, best_i
            while True:
                order.append(cur)
                p = prev.get((mask, cur))
                if p is None:
                    break
                mask ^= (1 << cur)
                cur = p
            order.reverse()
            return [stops[idx] for idx in order], best_total
        return [], math.inf

    def order_valid(seq):
        seen_mask = 0
        for idx in seq:
            if tide_flags[idx] and (seen_mask & pre_mask) != pre_mask:
                return False
            seen_mask |= (1 << idx)
        return True

    remaining = list(range(n))
    cur_node = start_node
    order = []
    seen_mask = 0
    while remaining:
        allowed = [idx for idx in remaining if not (tide_flags[idx] and (seen_mask & pre_mask) != pre_mask)]
        if not allowed:
            return [], math.inf
        nxt = min(allowed, key=lambda idx: dist_fn(cur_node, nodes[idx]))
        order.append(nxt)
        remaining.remove(nxt)
        seen_mask |= (1 << nxt)
        cur_node = nodes[nxt]

    def total_len(seq):
        if not seq:
            return dist_fn(start_node, end_node)
        total = dist_fn(start_node, nodes[seq[0]])
        for a, b in zip(seq, seq[1:]):
            total += dist_fn(nodes[a], nodes[b])
        total += dist_fn(nodes[seq[-1]], end_node)
        return total

    improved = True
    best_len = total_len(order)
    while improved:
        improved = False
        for i in range(n - 1):
            for j in range(i + 1, n):
                cand = order[:i] + order[i:j + 1][::-1] + order[j + 1:]
                if not order_valid(cand):
                    continue
                cl = total_len(cand)
                if cl + 1e-3 < best_len:
                    order = cand
                    best_len = cl
                    improved = True
    return [stops[idx] for idx in order], best_len


def plan_one_key_route(
    start_node, end_node, must_stops, key_rooms, chest_rooms, dist_fn,
    max_extra_chests=2, max_dist=3800, min_dist_detour=1100, forced_key=None
):
    """Single-key-only solo planner: at most 1 key room + nearby high-value chest rooms."""
    base_must = list(must_stops)
    has_key = any(s.get('keys', 0) > 0 for s in base_must)

    anchor = list(base_must)
    anchor_len = math.inf
    if not has_key and key_rooms:
        if forced_key is not None and forced_key in key_rooms:
            anchor, anchor_len = solve_open_tsp(start_node, end_node, base_must + [forced_key], dist_fn)
        else:
            best_anchor = None
            for k in key_rooms:
                cand_order, cand_len = solve_open_tsp(start_node, end_node, base_must + [k], dist_fn)
                if cand_len < anchor_len:
                    anchor_len = cand_len
                    best_anchor = cand_order
            if best_anchor is not None:
                anchor = best_anchor
    else:
        anchor, anchor_len = solve_open_tsp(start_node, end_node, base_must, dist_fn)

    selected = list(anchor)
    cur_len = anchor_len
    if max_extra_chests <= 0:
        return selected, cur_len

    pool = [c for c in chest_rooms if c not in selected and c.get('lootScore', 0) >= 0.45]
    if not pool:
        pool = [c for c in chest_rooms if c not in selected and (c.get('gold', 0) + c.get('glass', 0)) > 0]

    anchor_over_budget = cur_len > max_dist
    extra_limit = 1 if anchor_over_budget else max_extra_chests
    detour_limit = 450.0 if anchor_over_budget else float(min_dist_detour)

    added = 0
    while pool and added < extra_limit:
        best_cand = None
        best_order = None
        best_len = math.inf
        best_ratio = -1.0
        for cand in pool:
            cand_order, cand_len = solve_open_tsp(start_node, end_node, selected + [cand], dist_fn)
            if not math.isfinite(cand_len):
                continue
            detour = max(0.0, cand_len - cur_len)
            if detour > detour_limit:
                continue
            if not anchor_over_budget and cand_len > max_dist and not (detour <= 480.0 and cand_len <= max_dist + 350):
                continue
            ratio = cand.get('lootScore', 0.1) / max(120.0, detour)
            if ratio > best_ratio:
                best_ratio = ratio
                best_cand = cand
                best_order = cand_order
                best_len = cand_len
        if best_cand is None:
            break
        selected = best_order
        cur_len = best_len
        pool.remove(best_cand)
        added += 1

    return selected, cur_len


def format_loot_note(prefix, glass, gold, purple=0):
    parts = []
    if glass > 0:
        parts.append(f'{glass}琉')
    if gold > 0:
        parts.append(f'{gold}金')
    if purple > 0:
        parts.append(f'{purple}紫')
    if not parts:
        return '无固定高阶箱'
    return f'{prefix} ' + '+'.join(parts)


def build_route_entry(route_id, name, desc, color, start_room, end_room, ordered_stops, floor):
    waypoints = [start_room] + ordered_stops + [end_room]
    merged_pts = []
    total_dist = 0.0
    for a, b in zip(waypoints, waypoints[1:]):
        seg, d = reconstruct_path(floor, a['node'], b['node'])
        if seg is None:
            seg = [a['pixel'], b['pixel']]
            d = math.dist(a['pixel'], b['pixel'])
        total_dist += d
        if not merged_pts:
            merged_pts.extend(seg)
        else:
            merged_pts.extend(seg[1:] if seg[0] == merged_pts[-1] else seg)
    simplified = rdp_simplify(merged_pts, eps=5.0)
    points = [[round(p[0], 1), round(p[1], 1)] for p in simplified]

    raye_rooms = sum(1 for r in ordered_stops if r['raye'] > 0)
    key_rooms = sum(1 for r in ordered_stops if r['keys'] > 0)
    rock_rooms = sum(1 for r in ordered_stops if r['rock'] > 0)
    gold_total = sum(r['gold'] for r in ordered_stops)
    glass_total = sum(r['glass'] for r in ordered_stops)
    exp_gold = round(sum(r.get('expGold', 0.0) for r in ordered_stops), 1)
    exp_glass = round(sum(r.get('expGlass', 0.0) for r in ordered_stops), 1)
    eggs_total = sum(r['eggs'] for r in ordered_stops)

    stops_out = [
        {
            'roomId': r['roomId'],
            'kind': r['kind'],
            'label': r['label'],
            'pixel': [round(r['pixel'][0], 1), round(r['pixel'][1], 1)],
            'raye': r['raye'],
            'rock': r['rock'],
            'keys': r['keys'],
            'gold': r['gold'],
            'glass': r['glass'],
            'expGold': r.get('expGold', 0.0),
            'expGlass': r.get('expGlass', 0.0),
            'lootNote': r.get('lootNote', ''),
            'isTide': bool(r.get('isTide', False)),
            'eggs': r['eggs'],
        }
        for r in ordered_stops
    ]
    return {
        'id': route_id,
        'name': name,
        'desc': desc,
        'color': color,
        'isAuto': True,
        'startKind': start_room['kind'],
        'endKind': end_room['kind'],
        'distancePixels': round(total_dist, 1),
        'rayeRooms': raye_rooms,
        'keyRooms': key_rooms,
        'rockRooms': rock_rooms,
        'goldChests': gold_total,
        'glassChests': glass_total,
        'expGold': exp_gold,
        'expGlass': exp_glass,
        'eggs': eggs_total,
        'stops': stops_out,
        'points': points,
    }


def generate():
    maps_out_dir = OUT_DIR / 'assets/maps'
    icons_out_dir = OUT_DIR / 'assets/icons'
    maps_out_dir.mkdir(parents=True, exist_ok=True)
    icons_out_dir.mkdir(parents=True, exist_ok=True)

    scenes = json.loads((SOURCE / 'source-tables.json').read_text(encoding='utf8'))['scenes']
    catalog = json.loads((SOURCE / 'marker-icons.json').read_text(encoding='utf8'))
    diff_data = json.loads((SOURCE / 'difficulty.json').read_text(encoding='utf8'))
    chaos_rule = diff_data.get('rewardRules', {}).get('Chaos-room', {})
    tier_weights = {lv: int(chaos_rule.get(f'G{lv}', 0)) for lv in (2, 3, 4, 5, 6)}
    total_weight = sum(tier_weights.values()) or 20
    hi_weights = {lv: tier_weights[lv] for lv in (4, 5, 6)}
    egg_prob_pct = int(round(float(chaos_rule.get('EggProbability', 0.25)) * 100))
    loot_rules = {
        'chaosRoomWeights': {f'G{lv}': round(w * 100 / total_weight) for lv, w in tier_weights.items()},
        'eggProb': egg_prob_pct,
        'keyRoomFixed': '1琉+2金+2紫',
    }
    for asset in catalog['assets'].values():
        src = SOURCE / asset['image']
        dst = icons_out_dir / Path(asset['image']).name
        shutil.copyfile(src, dst)

    icon_map = {}
    for cat, type_id in [('chest_gold', 2010), ('chest_glass', 2011)]:
        rk = catalog['rewardTypes'].get(str(type_id), catalog['rewardTypes'].get(type_id))
        icon_map[cat] = 'assets/icons/' + Path(catalog['assets'][rk]['image']).name
    for cat, rk in catalog['categories'].items():
        if cat in CATEGORIES and rk in catalog['assets']:
            icon_map[cat] = 'assets/icons/' + Path(catalog['assets'][rk]['image']).name
    if 'key_orange' in icon_map:
        icon_map['key_random'] = icon_map['key_orange']

    maps_data = []
    batch_counts = collections.Counter()
    for mid in active_map_ids(SOURCE):
        record = json.loads((SOURCE / 'maps' / f'{mid}.json').read_text(encoding='utf8'))
        clean_src = CLEAN_MAPS / f'{mid}.png'
        raw_src = RAW_MAPS / f'UI_Img_Map_{mid}.png'
        dst_png = maps_out_dir / f'{mid}.png'
        if clean_src.exists():
            shutil.copyfile(clean_src, dst_png)
        else:
            shutil.copyfile(raw_src, dst_png)

        floor_img = Image.open(raw_src)
        floor = Floor(floor_img)
        bridges = add_passable_room_links(floor, record, floor_img)

        raw_all_pins = [p for p in display_pins(record['pins']) if 6 in p.get('difficultyCandidates', [])]
        # Deduplicate overlapping candidate pin copies within the same (roomId, sandboxLevel, category)
        all_pins = []
        seen_pin_keys = set()
        for p in raw_all_pins:
            loc = p.get('local')
            if loc is not None and len(loc) >= 3:
                pk = (p.get('roomId'), p.get('sandboxLevel', 0), p['category'], round(loc[0]), round(loc[2]))
            else:
                pk = (p.get('roomId'), p.get('sandboxLevel', 0), p['category'], round(p['pixel'][0]), round(p['pixel'][1]))
            if pk in seen_pin_keys:
                continue
            seen_pin_keys.add(pk)
            all_pins.append(p)
        if mid >= 20071:
            batch = 'S2'
        elif any(p['category'] == 'rock_boss' for p in all_pins):
            batch = 'S1岩'
        else:
            batch = 'S1初'
        batch_counts[batch] += 1

        pg = portal_geometry(record, scenes[str(mid)]['mapImageScale'])
        ea, eb = pg['entrance'], pg['exit']
        cell = entrance_grid_cell(ea, record['bounds'])

        by_room = collections.defaultdict(list)
        for p in all_pins:
            by_room[p.get('roomId')].append(p)

        entrance_pin = next((p for p in all_pins if p['category'] == 'entrance'), None)
        exit_pin = next((p for p in all_pins if p['category'] == 'exit'), None)
        ent_px = entrance_pin['pixel'] if entrance_pin else ea
        ext_px = exit_pin['pixel'] if exit_pin else eb
        ent_node = safe_snap(floor, ent_px)
        ext_node = safe_snap(floor, ext_px)

        start_room = {
            'roomId': entrance_pin.get('roomId', -1) if entrance_pin else -1,
            'kind': 'entrance',
            'label': '正门',
            'pixel': floor.pixel(ent_node),
            'node': ent_node,
            'raye': 0, 'rock': 0, 'keys': 0, 'gold': 0, 'glass': 0, 'eggs': 0,
        }
        exit_room = {
            'roomId': exit_pin.get('roomId', -2) if exit_pin else -2,
            'kind': 'exit',
            'label': '后门',
            'pixel': floor.pixel(ext_node),
            'node': ext_node,
            'raye': 0, 'rock': 0, 'keys': 0, 'gold': 0, 'glass': 0, 'eggs': 0,
        }

        room_prefab_by_id = {r['id']: r['prefab'] for r in record['rooms']}
        rooms_summary = []
        for rid, rpins in by_room.items():
            if rid is None:
                continue
            if any(p['category'] in ('entrance', 'exit') for p in rpins):
                continue
            raye = sum(1 for p in rpins if p['category'] == 'raye_boss')
            rock = sum(1 for p in rpins if p['category'] == 'rock_boss')
            keys = sum(1 for p in rpins if p['category'] == 'key_orange')
            eggs = sum(1 for p in rpins if p['category'] == 'egg')
            any_chest = any(p['category'] in ('chest_gold', 'chest_glass') for p in rpins)
            if raye == 0 and rock == 0 and keys == 0 and not any_chest and eggs == 0:
                continue

            cx = sum(p['pixel'][0] for p in rpins) / len(rpins)
            cy = sum(p['pixel'][1] for p in rpins) / len(rpins)
            anchor_pin = min(rpins, key=lambda p: math.hypot(p['pixel'][0] - cx, p['pixel'][1] - cy))
            node = safe_snap(floor, anchor_pin['pixel'])

            presets = []
            max_gold = 0
            max_glass = 0
            best_gold = 0
            best_glass = 0
            exp_gold = 0.0
            exp_glass = 0.0
            loot_note = ''

            if keys > 0:
                # In-game key rooms spawn fixed 1琉+2金+2紫; client rows hold duplicate candidate spots.
                gold = max_gold = best_gold = 2
                glass = max_glass = best_glass = 1
                exp_gold = 2.0
                exp_glass = 1.0
                loot_note = '固定 1琉+2金+2紫'
                presets = [{'tier': '固定', 'prob': 100, 'gold': 2, 'glass': 1, 'purple': 2}]
            elif raye > 0 or rock > 0:
                sb0 = [p for p in rpins if p.get('sandboxLevel', 0) == 0]
                src_pins = sb0 if sb0 else rpins
                gold = max_gold = best_gold = sum(1 for p in src_pins if p['category'] == 'chest_gold')
                glass = max_glass = best_glass = sum(1 for p in src_pins if p['category'] == 'chest_glass')
                exp_gold = float(gold)
                exp_glass = float(glass)
                loot_note = format_loot_note('固定', glass, gold)
                if gold > 0 or glass > 0:
                    presets = [{'tier': '固定', 'prob': 100, 'gold': gold, 'glass': glass}]
            else:
                tier_gold = {4: 0, 5: 0, 6: 0}
                tier_glass = {4: 0, 5: 0, 6: 0}
                has_hi_sb = False
                for p in rpins:
                    lv = p.get('sandboxLevel', 0)
                    if lv in hi_weights:
                        has_hi_sb = True
                        if p['category'] == 'chest_gold':
                            tier_gold[lv] += 1
                        elif p['category'] == 'chest_glass':
                            tier_glass[lv] += 1
                if has_hi_sb:
                    for lv in (6, 5, 4):
                        g, gl = tier_gold[lv], tier_glass[lv]
                        if g > 0 or gl > 0:
                            presets.append({
                                'tier': f'G{lv}',
                                'prob': round(hi_weights[lv] * 100 / total_weight),
                                'gold': g,
                                'glass': gl,
                            })
                    if presets:
                        best_p = max(presets, key=lambda pr: (pr['glass'], pr['gold']))
                        best_gold, best_glass = best_p['gold'], best_p['glass']
                        max_gold = max(pr['gold'] for pr in presets)
                        max_glass = max(pr['glass'] for pr in presets)
                        loot_note = format_loot_note('最高', best_glass, best_gold)
                    else:
                        loot_note = '仅低档箱'
                    exp_gold = round(sum((w / float(total_weight)) * tier_gold[lv] for lv, w in hi_weights.items()), 2)
                    exp_glass = round(sum((w / float(total_weight)) * tier_glass[lv] for lv, w in hi_weights.items()), 2)
                    gold, glass = max_gold, max_glass
                else:
                    g = sum(1 for p in rpins if p['category'] == 'chest_gold')
                    gl = sum(1 for p in rpins if p['category'] == 'chest_glass')
                    gold = max_gold = best_gold = g
                    glass = max_glass = best_glass = gl
                    exp_gold = float(g)
                    exp_glass = float(gl)
                    loot_note = format_loot_note('固定', gl, g) if (g or gl) else '仅蛋巢'
                    if g or gl:
                        presets = [{'tier': '固定', 'prob': 100, 'gold': g, 'glass': gl}]

            loot_score = round(exp_gold + exp_glass * 3.0, 2)
            is_tide = room_prefab_by_id.get(rid) in TIDE_PREFABS

            if raye > 0:
                kind = 'raye'
                label = f'蓬蓬羊房({rid})'
                priority = 100000 + keys * 1000 + loot_score * 100
            elif keys > 0:
                kind = 'key'
                label = f'钥匙房({rid})'
                priority = 10000 + loot_score * 100
            elif rock > 0:
                kind = 'rock'
                label = f'岩球郎房({rid})'
                priority = 5000 + loot_score * 100
            elif max_gold + max_glass > 0:
                kind = 'chest'
                label = f'退潮箱房({rid})' if is_tide else f'宝箱房({rid})'
                if is_tide and not loot_note.startswith('退潮'):
                    loot_note = f'退潮 · {loot_note}'
                priority = loot_score * 100 + max_glass * 20 + max_gold * 5 + eggs
            else:
                kind = 'egg'
                label = f'蛋巢房({rid})'
                priority = eggs

            rooms_summary.append({
                'roomId': rid,
                'kind': kind,
                'label': label,
                'pixel': floor.pixel(node),
                'node': node,
                'raye': raye,
                'rock': rock,
                'keys': keys,
                'gold': gold,
                'glass': glass,
                'bestGold': best_gold,
                'bestGlass': best_glass,
                'expGold': exp_gold,
                'expGlass': exp_glass,
                'lootScore': loot_score,
                'lootNote': loot_note,
                'isTide': is_tide,
                'presets': presets,
                'eggs': eggs,
                'priority': priority,
            })

        rooms_summary.sort(key=lambda r: -r['priority'])

        ent_dists, _ = floor.distances(ent_node)
        reachable = [r for r in rooms_summary if r['node'] in ent_dists]
        raye_rooms = [r for r in reachable if r['raye'] > 0]
        key_rooms = [r for r in reachable if r['raye'] == 0 and r['keys'] > 0]
        rock_rooms = [r for r in reachable if r['raye'] == 0 and r['keys'] == 0 and r['rock'] > 0]
        chest_rooms = sorted(
            [r for r in reachable if r['raye'] == 0 and r['keys'] == 0 and r['rock'] == 0 and (r['gold'] + r['glass']) > 0],
            key=lambda r: (-r['lootScore'], -r['glass'], -r['gold'], -r['eggs'])
        )

        def dist_fn(a, b):
            if a == b:
                return 0.0
            d, _ = floor.distances(a)
            return d.get(b, math.inf)

        # Route A: Single-key solo Entrance -> Exit (raye if present + 1 best key room + <=2 nearby chests)
        order_a, _ = plan_one_key_route(
            ent_node, ext_node, raye_rooms, key_rooms, chest_rooms,
            dist_fn, max_extra_chests=2, max_dist=3800, min_dist_detour=1100
        )
        route_a = build_route_entry(
            'auto_a', '自动A · 单钥匙顺路(正门→后门)',
            '每次只带1把钥匙：蓬蓬羊(若有)+最顺路1钥匙房+周边高箱房，后门撤离',
            '#4de8f5', start_room, exit_room, order_a, floor
        )

        # Route B: Nearest single key room to entrance + nearby raye (if detour<=1000) + <=2 nearby chests -> back to entrance
        nearest_key = min(key_rooms, key=lambda r: dist_fn(ent_node, r['node'])) if key_rooms else None
        must_b = []
        if raye_rooms and nearest_key is not None:
            _, base_b_len = solve_open_tsp(ent_node, ent_node, [nearest_key], dist_fn)
            _, with_raye_len = solve_open_tsp(ent_node, ent_node, raye_rooms + [nearest_key], dist_fn)
            if with_raye_len - base_b_len <= 1000:
                must_b = list(raye_rooms)
        elif raye_rooms:
            must_b = list(raye_rooms)

        order_b, _ = plan_one_key_route(
            ent_node, ent_node, must_b, key_rooms, chest_rooms,
            dist_fn, max_extra_chests=2, max_dist=3800, min_dist_detour=1100,
            forced_key=nearest_key
        )
        route_b = build_route_entry(
            'auto_b', '自动B · 最近单钥匙半场(回正门)',
            '以离正门最近的1个钥匙房为核心，顺手捡周边金箱/顺路boss，原路回正门撤离',
            '#f5c95a', start_room, start_room, order_b, floor
        )

        # Route C: S1岩 optional 1 key + 岩球郎 | others fastest 1 key + 蓬蓬羊 extract
        if rock_rooms:
            ord_exit, len_exit = plan_one_key_route(
                ent_node, ext_node, rock_rooms, key_rooms, chest_rooms,
                dist_fn, max_extra_chests=1, max_dist=4400, min_dist_detour=800
            )
            ord_ent, len_ent = plan_one_key_route(
                ent_node, ent_node, rock_rooms, key_rooms, chest_rooms,
                dist_fn, max_extra_chests=1, max_dist=4400, min_dist_detour=800
            )
            if len_exit <= len_ent:
                route_c = build_route_entry(
                    'auto_c', '自动C · 单钥匙+岩球郎(选近门)',
                    '1个钥匙房+岩球郎(可选)+顺路箱房，选较近的后门撤离',
                    '#ff9f5a', start_room, exit_room, ord_exit, floor
                )
            else:
                route_c = build_route_entry(
                    'auto_c', '自动C · 单钥匙+岩球郎(选近门)',
                    '1个钥匙房+岩球郎(可选)+顺路箱房，选较近的正门撤离',
                    '#ff9f5a', start_room, start_room, ord_ent, floor
                )
        else:
            ord_exit, len_exit = plan_one_key_route(
                ent_node, ext_node, raye_rooms, key_rooms, chest_rooms,
                dist_fn, max_extra_chests=0, max_dist=3800, min_dist_detour=0
            )
            ord_ent, len_ent = plan_one_key_route(
                ent_node, ent_node, raye_rooms, key_rooms, chest_rooms,
                dist_fn, max_extra_chests=0, max_dist=3800, min_dist_detour=0
            )
            if len_exit <= len_ent:
                route_c = build_route_entry(
                    'auto_c', '自动C · 极速单钥匙保底(选近门)',
                    '仅打蓬蓬羊(若有)+1个钥匙房，留足时间从较近的后门撤离',
                    '#ff7b89', start_room, exit_room, ord_exit, floor
                )
            else:
                route_c = build_route_entry(
                    'auto_c', '自动C · 极速单钥匙保底(选近门)',
                    '仅打蓬蓬羊(若有)+1个钥匙房，留足时间从较近的正门撤离',
                    '#ff7b89', start_room, start_room, ord_ent, floor
                )

        pins_out = [
            {
                'id': p.get('id', ''),
                'cat': p['category'],
                'x': round(p['pixel'][0], 1),
                'y': round(p['pixel'][1], 1),
                'roomId': p.get('roomId'),
                'floor': p.get('floor', 1),
                'supp': p.get('provenance') == 'template_supplement',
            }
            for p in all_pins
        ]

        rooms_out = [
            {
                'roomId': r['roomId'],
                'kind': r['kind'],
                'label': r['label'],
                'pixel': [round(r['pixel'][0], 1), round(r['pixel'][1], 1)],
                'raye': r['raye'],
                'rock': r['rock'],
                'keys': r['keys'],
                'gold': r['gold'],
                'glass': r['glass'],
                'bestGold': r['bestGold'],
                'bestGlass': r['bestGlass'],
                'expGold': r['expGold'],
                'expGlass': r['expGlass'],
                'lootScore': r['lootScore'],
                'lootNote': r['lootNote'],
                'isTide': r['isTide'],
                'presets': r['presets'],
                'eggs': r['eggs'],
                'reachable': r['node'] in ent_dists,
            }
            for r in rooms_summary
        ]

        maps_data.append({
            'id': mid,
            'batch': batch,
            'isS2': batch == 'S2',
            'entranceCell': cell,
            'size': record['size'],
            'bounds': record['bounds'],
            'image': f'assets/maps/{mid}.png',
            'pins': pins_out,
            'rooms': rooms_out,
            'autoRoutes': [route_a, route_b, route_c],
        })
        print(f'[{batch}][入口{GRID_CELLS[cell]}] {mid} (bridges={bridges}): '
              f'A={route_a["distancePixels"]:.0f}px({len(order_a)}房,钥{route_a["keyRooms"]}) '
              f'B={route_b["distancePixels"]:.0f}px({len(order_b)}房,钥{route_b["keyRooms"]}) '
              f'C={route_c["distancePixels"]:.0f}px({len(route_c["stops"])}房,钥{route_c["keyRooms"]})')

    payload = {
        'version': 4,
        'gridCells': GRID_CELLS,
        'lootRules': loot_rules,
        'categories': CATEGORIES,
        'icons': icon_map,
        'maps': maps_data,
    }
    js_path = OUT_DIR / 'data.js'
    js_path.write_text(
        'window.PLANNER_DATA=' + json.dumps(payload, ensure_ascii=False, separators=(',', ':')) + ';\n',
        encoding='utf8'
    )
    print(f'Batches: {dict(batch_counts)}')
    print(f'Done! Generated {len(maps_data)} maps -> {js_path} ({js_path.stat().st_size:,} bytes)')


if __name__ == '__main__':
    generate()
