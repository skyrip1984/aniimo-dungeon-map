"""Stage only audited, offline map assets for the independent Android app."""
import base64
import gzip
import hashlib
import json
import shutil
import struct
import sys
from pathlib import Path
import numpy as np
from PIL import Image, ImageFilter
from map_common import CATEGORIES, active_map_ids, display_icons, display_pins, portal_geometry

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / 'exports/grab-eggs-data'
OUTPUT = ROOT / 'mobile/android/app/src/main/assets/generated'
MATCH_GRID_SIZE = 512
DEFAULT_FRONT_OUTER_SEC = 18
DEFAULT_BACK_OUTER_SEC = 55


def _clean_dungeon_map(source_path, target_path):
    """Strip thick dark outer padding/shadow blocks around rooms, keeping a crisp tight contour."""
    img = Image.open(source_path).convert('RGBA')
    arr = np.array(img, dtype=np.uint8)
    r = arr[:, :, 0].astype(np.int32)
    g = arr[:, :, 1].astype(np.int32)
    b = arr[:, :, 2].astype(np.int32)
    a = arr[:, :, 3].astype(np.int32)
    lum = (299 * r + 587 * g + 114 * b) // 1000
    sat = np.maximum(np.maximum(r, g), b) - np.minimum(np.minimum(r, g), b)
    room_mask = (a >= 120) & ((lum >= 82) | (sat >= 24))
    outline_img = Image.fromarray((room_mask.astype(np.uint8) * 255))
    outline_img = outline_img.filter(ImageFilter.MaxFilter(9)).filter(ImageFilter.GaussianBlur(0.8))
    mask_f = np.array(outline_img, dtype=np.float32) / 255.0
    out = arr.copy()
    new_a = np.clip(np.round(a.astype(np.float32) * mask_f), 0, 255).astype(np.uint8)
    out[:, :, 3] = new_a
    out[new_a == 0, :3] = 0
    target_path.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray(out).save(target_path, optimize=True)


def _build_wireframe_map(source_path, target_path):
    """Build a crisp translucent wireframe contour map for low-interference gameplay overlay."""
    img = Image.open(source_path).convert('RGBA')
    arr = np.array(img, dtype=np.uint8)
    r = arr[:, :, 0].astype(np.int32)
    g = arr[:, :, 1].astype(np.int32)
    b = arr[:, :, 2].astype(np.int32)
    a = arr[:, :, 3].astype(np.int32)
    lum = (299 * r + 587 * g + 114 * b) // 1000
    sat = np.maximum(np.maximum(r, g), b) - np.minimum(np.minimum(r, g), b)
    room_mask = (a >= 120) & ((lum >= 82) | (sat >= 24))

    mask_img = Image.fromarray((room_mask.astype(np.uint8) * 255))
    outer = np.array(mask_img.filter(ImageFilter.MaxFilter(7))) > 127
    inner = np.array(mask_img.filter(ImageFilter.MinFilter(5))) > 127
    contour = outer & (~inner)
    contour_img = Image.fromarray((contour.astype(np.uint8) * 255))
    halo = (np.array(contour_img.filter(ImageFilter.MaxFilter(3))) > 127) & (~contour)

    out = np.zeros_like(arr)
    out[inner] = [16, 42, 54, 24]
    out[halo] = [12, 28, 36, 175]
    out[contour] = [175, 242, 255, 225]
    target_path.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray(out).save(target_path, optimize=True)


def _load_planner_routes():
    data_js = ROOT / 'route-planner/data.js'
    if not data_js.exists():
        import sys
        sys.path.insert(0, str(ROOT / 'scripts'))
        import generate_planner_data
        generate_planner_data.generate()
    raw = data_js.read_text(encoding='utf8').strip()
    if raw.startswith('window.PLANNER_DATA='):
        raw = raw[len('window.PLANNER_DATA='):]
    if raw.endswith(';'):
        raw = raw[:-1]
    payload = json.loads(raw)
    routes_map = {}
    for m in payload.get('maps', []):
        out_list = []
        for r in m.get('autoRoutes', []):
            rid = r.get('id', '')
            if rid == 'auto_a':
                short_name = 'A后门'
            elif rid == 'auto_b':
                short_name = 'B回门'
            elif r.get('rockRooms', 0) > 0:
                short_name = 'C岩球'
            else:
                short_name = 'C保底'
            out_list.append({
                'id': rid,
                'name': r.get('name', short_name),
                'shortName': short_name,
                'color': r.get('color', '#4de8f5'),
                'points': r.get('points', []),
                'stops': [
                    {
                        'kind': s.get('kind', ''),
                        'label': s.get('label', ''),
                        'pixel': s.get('pixel', [0, 0]),
                        'isTide': bool(s.get('isTide', False)),
                    }
                    for s in r.get('stops', [])
                ],
            })
        routes_map[str(m['id'])] = out_list
    return routes_map


def _encode_match_grids(map_ids, target_path):
    """Write big-endian gzipped 512x512 alpha-weighted luminance grids for vision matching."""
    buf = bytearray()
    buf.extend(struct.pack('>ii', len(map_ids), MATCH_GRID_SIZE))
    for mid in map_ids:
        src_png = ROOT / f'exports/grab-eggs-dungeons/preview/UI_Img_Map_{mid}.png'
        im = Image.open(src_png).convert('RGBA').resize(
            (MATCH_GRID_SIZE, MATCH_GRID_SIZE), Image.Resampling.BILINEAR
        )
        arr = np.asarray(im, dtype=np.float32)
        lum = (0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2]) * (arr[:, :, 3] / 255.0)
        lum_u8 = np.clip(np.round(lum), 0, 255).astype(np.uint8)
        buf.extend(struct.pack('>i', mid))
        buf.extend(lum_u8.tobytes())
    target_path.write_bytes(gzip.compress(bytes(buf), compresslevel=9))


def _build_nav_data(map_ids):
    """Build compact walkable bitmask + bridge edges + target room list per dungeon."""
    sys.path.insert(0, str(ROOT / 'scripts'))
    import generate_planner_data as gpd
    from map_common import Floor

    planner_js = ROOT / 'route-planner/data.js'
    if not planner_js.exists():
        gpd.generate()
    raw = planner_js.read_text(encoding='utf8').strip()
    if raw.startswith('window.PLANNER_DATA='):
        raw = raw[len('window.PLANNER_DATA='):]
    if raw.endswith(';'):
        raw = raw[:-1]
    planner_payload = json.loads(raw)
    rooms_by_map = {int(m['id']): m.get('rooms', []) for m in planner_payload.get('maps', [])}

    nav = {}
    for mid in map_ids:
        record = json.loads((SOURCE / 'maps' / f'{mid}.json').read_text(encoding='utf8'))
        raw_png = ROOT / f'exports/grab-eggs-dungeons/preview/UI_Img_Map_{mid}.png'
        floor_img = Image.open(raw_png)
        floor = Floor(floor_img)
        gpd.add_passable_room_links(floor, record, floor_img)

        w, h = floor.width, floor.height
        mask = bytearray((w * h + 7) // 8)
        for node in floor.walkable:
            mask[node >> 3] |= (1 << (node & 7))

        # Record only extra edges not already implied by 8-connected walkable neighbors.
        seen_edges = set()
        bridges = []
        for u, edges in floor._neighbors.items():
            ux, uy = u % w, u // w
            for v, cost in edges:
                vx, vy = v % w, v // w
                dx, dy = abs(vx - ux), abs(vy - uy)
                implied = False
                if dx <= 1 and dy <= 1 and (dx or dy):
                    if dx and dy:
                        implied = (uy * w + vx in floor.walkable) and (vy * w + ux in floor.walkable)
                    else:
                        implied = True
                if implied:
                    continue
                key = (u, v) if u < v else (v, u)
                if key in seen_edges:
                    continue
                seen_edges.add(key)
                bridges.append([u, v, round(float(cost), 1)])

        pins = display_pins(record['pins'])
        ent_pin = next((p for p in pins if p['category'] == 'entrance' and p.get('provenance') == 'scene_reference'), None)
        ext_pin = next((p for p in pins if p['category'] == 'exit' and p.get('provenance') == 'scene_reference'), None)
        ent_node = gpd.safe_snap(floor, ent_pin['pixel']) if ent_pin else -1
        ext_node = gpd.safe_snap(floor, ext_pin['pixel']) if ext_pin else -1

        out_rooms = []
        for r in rooms_by_map.get(mid, []):
            if not r.get('reachable', True):
                continue
            if float(r.get('lootScore', 0)) <= 0 and r.get('raye', 0) <= 0 and r.get('keys', 0) <= 0 and r.get('rock', 0) <= 0:
                continue
            px = r.get('pixel', [0, 0])
            node = gpd.safe_snap(floor, px)
            out_rooms.append({
                'id': int(r['roomId']),
                'kind': r.get('kind', ''),
                'label': r.get('label', ''),
                'node': int(node),
                'x': round(float(px[0]), 1),
                'y': round(float(px[1]), 1),
                'lootScore': round(float(r.get('lootScore', 0)), 2),
                'isTide': bool(r.get('isTide', False)),
                'keys': int(r.get('keys', 0)),
                'raye': int(r.get('raye', 0)),
                'rock': int(r.get('rock', 0)),
            })

        nav[str(mid)] = {
            'step': floor.step,
            'w': w,
            'h': h,
            'walk': base64.b64encode(bytes(mask)).decode('ascii'),
            'bridges': bridges,
            'entNode': int(ent_node),
            'extNode': int(ext_node),
            'frontOuterSec': DEFAULT_FRONT_OUTER_SEC,
            'backOuterSec': DEFAULT_BACK_OUTER_SEC,
            'rooms': out_rooms,
        }
    return nav


def _dedup_display_pins(pins):
    """Merge stacked candidate copies of the same chest (G4/G5/G6) within ~6px."""
    kept = []
    chest_index = {}
    for pin in pins:
        cat = pin.get('category', '')
        if not cat.startswith('chest_'):
            kept.append(pin)
            continue
        px, py = pin['pixel']
        key = (cat, int(pin.get('floor', 1)), round(px / 6.0), round(py / 6.0))
        if key not in chest_index:
            chest_index[key] = len(kept)
            kept.append(dict(pin, difficultyCandidates=list(pin.get('difficultyCandidates', []))))
            continue
        idx = chest_index[key]
        existing = kept[idx]
        merged_diff = sorted(set(existing.get('difficultyCandidates', [])) | set(pin.get('difficultyCandidates', [])))
        if existing.get('provenance') == 'template_supplement' and pin.get('provenance') != 'template_supplement':
            chosen = dict(pin, difficultyCandidates=merged_diff)
            kept[idx] = chosen
        else:
            existing['difficultyCandidates'] = merged_diff
    return kept


def prepare():
    if OUTPUT.exists():
        shutil.rmtree(OUTPUT)
    OUTPUT.mkdir(parents=True, exist_ok=True)
    scenes = json.loads((SOURCE / 'source-tables.json').read_text(encoding='utf8'))['scenes']
    catalog = json.loads((SOURCE / 'marker-icons.json').read_text(encoding='utf8'))
    policy = json.loads((SOURCE / 'display-policy.json').read_text(encoding='utf8'))['scope']
    assert policy['kind'] == 'dungeon' and policy['loadLayerTextures'] is False
    records, expected = [], set()
    def copy(source, relative):
        target = (OUTPUT / relative).resolve()
        assert target.is_relative_to(OUTPUT.resolve())
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
        expected.add(relative)
    map_ids = active_map_ids(SOURCE)
    for mid in map_ids:
        assert mid in policy['sceneIds']
        original = json.loads((SOURCE / 'maps' / f'{mid}.json').read_text(encoding='utf8'))
        record = {key: original[key] for key in ('id', 'size', 'bounds')}
        record['image'] = f'maps/{mid}.png'
        record['wireImage'] = f'maps/{mid}_wire.png'
        record['portalGeometry'] = portal_geometry(original, scenes[str(mid)]['mapImageScale'])
        fields = ('id', 'category', 'iconKey', 'difficultyCandidates', 'pixel', 'provenance', 'floor')
        deduped = _dedup_display_pins(display_pins(original['pins']))
        record['pins'] = [{key: pin[key] for key in fields if key in pin} for pin in deduped]
        records.append(record)
        src_png = ROOT / f'exports/grab-eggs-dungeons/preview/UI_Img_Map_{mid}.png'
        _clean_dungeon_map(src_png, OUTPUT / record['image'])
        expected.add(record['image'])
        _build_wireframe_map(src_png, OUTPUT / record['wireImage'])
        expected.add(record['wireImage'])
    for asset in catalog['assets'].values():
        source = SOURCE / asset['image']
        assert hashlib.sha256(source.read_bytes()).hexdigest() == asset['sha256']
        copy(source, asset['image'])
    data = dict(maps=records, categories=CATEGORIES, icons=display_icons(catalog))
    (OUTPUT / 'maps.json').write_text(json.dumps(data, ensure_ascii=False, separators=(',', ':')), encoding='utf8')
    expected.add('maps.json')
    routes_payload = _load_planner_routes()
    (OUTPUT / 'routes.json').write_text(json.dumps(routes_payload, ensure_ascii=False, separators=(',', ':')), encoding='utf8')
    expected.add('routes.json')
    grids_path = OUTPUT / 'match_grids.bin.gz'
    _encode_match_grids(map_ids, grids_path)
    expected.add('match_grids.bin.gz')
    nav_path = OUTPUT / 'nav.json.gz'
    nav_payload = _build_nav_data(map_ids)
    nav_path.write_bytes(gzip.compress(json.dumps(nav_payload, ensure_ascii=False, separators=(',', ':')).encode('utf8'), compresslevel=9))
    expected.add('nav.json.gz')
    # Reject unexpected packaged assets rather than silently shipping old desktop workers.
    actual = {p.relative_to(OUTPUT).as_posix() for p in OUTPUT.rglob('*') if p.is_file()}
    if actual != expected:
        raise ValueError(f'Unexpected mobile assets: {sorted(actual - expected)}')
    icons = ROOT / 'mobile/android/app/src/main/res/drawable-nodpi'
    icons.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(ROOT / 'mobile/icon.png', icons / 'generated_app_icon.png')
    shutil.copyfile(SOURCE / 'icons/Img_Map_Mark_GrabEgg_Lair.png', icons / 'generated_egg.png')
    print(
        f'Android: {len(records)} maps, {sum(len(m["pins"]) for m in records)} candidates, '
        f'{len(routes_payload)} route sets, {len(expected)} asset files '
        f'(match_grids={grids_path.stat().st_size:,}B, nav={nav_path.stat().st_size:,}B).'
    )


if __name__ == '__main__':
    prepare()
