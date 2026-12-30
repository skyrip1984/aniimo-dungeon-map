"""Read-only extraction of outer island map (Scene.3005) and extraction boat icon
from the local PC client's YooAsset cache bundles.

Never modifies game files or executes game code.
Outputs (self-contained in repo for cloud/CI builds):
  - exports/grab-eggs-data/maps/outer_3005.webp
  - exports/grab-eggs-data/icons/Img_Map_Mark_GrabEgg_Extraction.png
  - exports/grab-eggs-data/outer-island.json (enriched with map & pixel coords)
"""
import hashlib
import json
import re
import struct
import sys
from pathlib import Path

import lz4.block
import numpy as np
from PIL import Image, ImageDraw, ImageFilter
import texture2ddecoder

sys.path.insert(0, str(Path(__file__).resolve().parent))
from pmdata import PMData, plain

ROOT = Path(__file__).resolve().parent.parent
DATA_DIR = ROOT / 'exports/grab-eggs-data'
CACHE_ROOT = Path(r'E:\temp\Yimo\game\Aniimo_Data\cvs\res\uab\win\DefaultPackage\CacheBundleFiles')
BUNDLE_3005 = CACHE_ROOT / '32' / '328249c20b71b10517c4c13f1deb7702' / 'cdata.uab'
BUNDLE_ICONS = CACHE_ROOT / 'e9' / 'e914f67109880e5adb0ad59e55a0509a' / 'cdata.uab'

# Official scene_data[3005] world -> 6144x4096 map calibration
FULL_W, FULL_H = 6144, 4096
CROP_X0, CROP_Y0, CROP_X1, CROP_Y1 = 256, 768, 5632, 3072
CROP_W, CROP_H = CROP_X1 - CROP_X0, CROP_Y1 - CROP_Y0  # 5376 x 2304
OUT_W, OUT_H = 2016, 864  # exact 3/8 scale

MAP_A = (5216.1, -1738.0)
MAP_B = (2592.7, -3620.2)
POINT_A = (538.3712, -27.21061)
POINT_B = (-117.5, -501.5)
SCALE_X = (MAP_B[0] - MAP_A[0]) / (POINT_B[0] - POINT_A[0])
SCALE_Z = (MAP_B[1] - MAP_A[1]) / (POINT_B[1] - POINT_A[1])
ISLAND_SCALE = 0.625  # per-island crisp export scale vs 5376x2304 crop space
# Official Chinese names from pmdata map_block_config_data[41011..41015] + fallback tight bounds
AREA_SPECS = {
    41011: ('古代港口', [200,  260, 1800, 1320]),
    41012: ('幽林废墟', [1800,   0, 3460,  980]),
    41013: ('遗忘沙滩', [3520,   0, 5280, 1180]),
    41014: ('瞭望山丘', [2860, 1060, 4860, 2060]),
    41015: ('礁石海湾', [780, 1320, 1920, 2304]),
}


def load_official_outer_polygons_and_names():
    """Read exact in-game names & region polygons for 41011..41015 from pmdata.bin."""
    import zipfile
    from pmdata import DEFAULT_ARCHIVE
    pm = PMData()
    with zipfile.ZipFile(DEFAULT_ARCHIVE) as z:
        ti = json.loads(z.read('xfs/luascripts/Data/I18N/NewTextMap_zh_CN.json'))
        tb = z.read('xfs/luascripts/Data/I18N/Compress_zh_CN.bin')

    def loc(k):
        e = ti.get(str(k))
        return tb[e[0]:e[0] + e[1]].decode('utf-8') if e else str(k)

    mb = pm.root['map_block_config_data']
    poly_tbl = pm.root['Scene.3005.scene_region_polygon_data']
    names = {}
    polys = {}
    for aid in AREA_SPECS:
        names[aid] = loc(mb[aid]['areaName'])
        pts = [plain(v) for v in poly_tbl[aid]['polygon'].values()]
        polys[aid] = [world_to_crop_pixel(pt[1], pt[3]) for pt in pts]
    return names, polys


def world_to_full_pixel(wx, wz):
    return (
        (wx - POINT_A[0]) * SCALE_X + MAP_A[0],
        -((wz - POINT_A[1]) * SCALE_Z + MAP_A[1]),
    )


def world_to_crop_pixel(wx, wz):
    fx, fy = world_to_full_pixel(wx, wz)
    return [round(fx - CROP_X0, 1), round(fy - CROP_Y0, 1)]


def unpack_unityfs(path):
    raw = Path(path).read_bytes()
    off = 0

    def r_cstr():
        nonlocal off
        end = raw.index(b'\x00', off)
        s = raw[off:end].decode('utf-8', 'replace')
        off = end + 1
        return s

    sig = r_cstr()
    assert sig == 'UnityFS', f'Unexpected signature: {sig}'
    ver = struct.unpack_from('>I', raw, off)[0]
    off += 4
    r_cstr()
    r_cstr()
    _size, csize, usize, flags = struct.unpack_from('>QIII', raw, off)
    off += 20
    if ver >= 7:
        off = (off + 15) & ~15
    cinfo_at_end = bool(flags & 0x80)
    ctype = flags & 0x3F
    cinfo = raw[len(raw) - csize:] if cinfo_at_end else raw[off:off + csize]
    data_off = off if cinfo_at_end else off + csize
    binfo = cinfo if ctype == 0 else lz4.block.decompress(cinfo, uncompressed_size=usize)

    bo = 16
    bcnt = struct.unpack_from('>I', binfo, bo)[0]
    bo += 4
    blocks = [struct.unpack_from('>IIH', binfo, bo + i * 10) for i in range(bcnt)]
    bo += bcnt * 10
    ncnt = struct.unpack_from('>I', binfo, bo)[0]
    bo += 4
    nodes = []
    for _ in range(ncnt):
        no, ns, nf = struct.unpack_from('>QQI', binfo, bo)
        bo += 20
        end = binfo.index(b'\x00', bo)
        nn = binfo[bo:end].decode('utf-8', 'replace')
        bo = end + 1
        nodes.append((nn, no, ns, nf))

    out = bytearray()
    pos = data_off
    if (flags & 0x200) and not cinfo_at_end:
        pos = (pos + 15) & ~15
    for bu, bc, bf in blocks:
        chunk = raw[pos:pos + bc]
        pos += bc
        bt = bf & 0x3F
        out.extend(chunk if bt == 0 else lz4.block.decompress(chunk, uncompressed_size=bu))
    return {nn: bytes(out[no:no + ns]) for nn, no, ns, _ in nodes}


def decode_texture_chunk(chunk, w, h, fmt):
    if fmt == 4:  # RGBA32
        arr = np.frombuffer(chunk, dtype=np.uint8).reshape((h, w, 4)).copy()
        return arr[::-1]
    elif fmt == 3:  # RGB24
        rgb = np.frombuffer(chunk, dtype=np.uint8).reshape((h, w, 3))
        alpha = np.full((h, w, 1), 255, dtype=np.uint8)
        return np.concatenate([rgb, alpha], axis=2)[::-1]
    elif fmt == 10:  # DXT1 / BC1
        bgra = texture2ddecoder.decode_bc1(chunk, w, h)
    elif fmt == 12:  # DXT5 / BC3
        bgra = texture2ddecoder.decode_bc3(chunk, w, h)
    elif fmt == 25:  # BC7
        bgra = texture2ddecoder.decode_bc7(chunk, w, h)
    elif fmt == 1:  # Alpha8
        raise ValueError('Unsupported Alpha8')
    else:
        raise ValueError(f'Unsupported TextureFormat: {fmt}')
    arr = np.frombuffer(bgra, dtype=np.uint8).reshape((h, w, 4))[:, :, [2, 1, 0, 3]].copy()
    return arr[::-1]


def extract_outer_map(names, polys):
    print(f'Unpacking {BUNDLE_3005} ...')
    files = unpack_unityfs(BUNDLE_3005)
    ress = next(v for k, v in files.items() if k.endswith('.resS'))
    cab = next(v for k, v in files.items() if not k.endswith('.resS'))

    canvas = np.zeros((FULL_H, FULL_W, 3), dtype=np.uint8)
    count = 0
    for m in re.finditer(rb'UI_Img_Map_3005_(\d+)_(\d+)', cab):
        pos = m.start()
        name = m.group(0).decode('ascii')
        nlen = struct.unpack_from('<i', cab, pos - 4)[0]
        if nlen != len(name):
            continue
        o = pos + ((nlen + 3) & ~3)
        arch = cab.find(b'archive:/', o, o + 200)
        if arch < 0:
            continue
        s_off, s_sz = struct.unpack_from('<QI', cab, arch - 16)
        vals = struct.unpack_from('<10i', cab, o)
        w, h, fmt = vals[2], vals[3], vals[6]
        tx, ty = int(m.group(1)), int(m.group(2))
        rgba = decode_texture_chunk(ress[s_off:s_off + s_sz], w, h, fmt)
        canvas[ty * 256:(ty + 1) * 256, tx * 256:(tx + 1) * 256] = rgba[:, :, :3]
        count += 1

    assert count == 384, f'Expected 384 tiles for 3005, got {count}'
    crop = canvas[CROP_Y0:CROP_Y1, CROP_X0:CROP_X1]
    assert crop.shape == (CROP_H, CROP_W, 3)
    out_img = Image.fromarray(crop).resize((OUT_W, OUT_H), Image.Resampling.LANCZOS)
    out_path = DATA_DIR / 'maps' / 'outer_3005.webp'
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_img.save(out_path, format='WEBP', quality=92, method=6)
    print(f'Saved {out_path} ({out_path.stat().st_size:,} B, {OUT_W}x{OUT_H}, {count} tiles stitched)')

    crop_rects = {}
    for aid, (_fallback_name, (fx0, fy0, fx1, fy1)) in AREA_SPECS.items():
        name = names[aid]
        poly = polys[aid]
        pxs = [p[0] for p in poly]
        pys = [p[1] for p in poly]
        # Fit tightly to the official region polygon while keeping the island & pins inside
        x0 = max(0, int(round(max(fx0 - 120, min(pxs) - 24))))
        y0 = max(0, int(round(max(fy0 - 120, min(pys) - 24))))
        x1 = min(CROP_W, int(round(min(fx1 + 120, max(pxs) + 24))))
        y1 = min(CROP_H, int(round(min(fy1 + 120, max(pys) + 24))))
        crop_rects[aid] = [x0, y0, x1, y1]

        sub = canvas[CROP_Y0 + y0:CROP_Y0 + y1, CROP_X0 + x0:CROP_X0 + x1]
        tw = max(1, int(round((x1 - x0) * ISLAND_SCALE)))
        th = max(1, int(round((y1 - y0) * ISLAND_SCALE)))
        rgb_img = Image.fromarray(sub).resize((tw, th), Image.Resampling.LANCZOS).convert('RGBA')
        # Clip cleanly to official in-game region polygon with gentle 2px feather
        mask = Image.new('L', (tw, th), 0)
        draw = ImageDraw.Draw(mask)
        scaled_poly = [((p[0] - x0) * ISLAND_SCALE, (p[1] - y0) * ISLAND_SCALE) for p in poly]
        draw.polygon(scaled_poly, fill=255)
        mask = mask.filter(ImageFilter.GaussianBlur(1.2))
        arr = np.array(rgb_img, dtype=np.uint8)
        m_arr = np.array(mask, dtype=np.uint8)
        arr[:, :, 3] = m_arr
        arr[m_arr == 0, :3] = 0
        sub_img = Image.fromarray(arr)
        sub_path = DATA_DIR / 'maps' / f'outer_{aid}.webp'
        sub_img.save(sub_path, format='WEBP', quality=92, method=6)
        print(f'Saved {sub_path} ({sub_path.stat().st_size:,} B, {tw}x{th}, {name}, rect={[x0,y0,x1,y1]})')
    return out_path, crop_rects


def extract_boat_icon():
    print(f'Unpacking {BUNDLE_ICONS} ...')
    files = unpack_unityfs(BUNDLE_ICONS)
    ress = next((v for k, v in files.items() if k.endswith('.resS')), b'')
    cab = next(v for k, v in files.items() if not k.endswith('.resS'))

    target_name = b'Img_Map_Mark_GrabEgg_Extraction'
    pos = -1
    search = 0
    while True:
        p = cab.find(target_name, search)
        if p < 0:
            break
        nlen = struct.unpack_from('<i', cab, p - 4)[0]
        if nlen == len(target_name):
            # Confirm it's followed by Texture2D header (not Sprite or other object)
            o = p + ((nlen + 3) & ~3)
            vals = struct.unpack_from('<10i', cab, o)
            if 16 <= vals[2] <= 1024 and 16 <= vals[3] <= 1024 and vals[6] in (1, 3, 4, 10, 12, 25):
                pos = p
                break
        search = p + 1

    assert pos >= 0, 'Could not find Texture2D Img_Map_Mark_GrabEgg_Extraction in bundle 5155!'
    o = pos + ((len(target_name) + 3) & ~3)
    vals = struct.unpack_from('<10i', cab, o)
    w, h, csize, fmt = vals[2], vals[3], vals[4], vals[6]
    arch = cab.find(b'archive:/', o, o + 240)
    if arch >= 0:
        s_off, s_sz = struct.unpack_from('<QI', cab, arch - 16)
        chunk = ress[s_off:s_off + s_sz]
        print(f'Found Extraction boat icon (streamed): {w}x{h} fmt={fmt} size={s_sz}')
    else:
        # Inline image data right before StreamData
        # Scan for image_data_size == csize
        idx = cab.find(struct.pack('<i', csize), o + 36, o + 160)
        assert idx >= 0, f'Cannot locate inline texture data for {target_name.decode()} (csize={csize})'
        chunk = cab[idx + 4:idx + 4 + csize]
        print(f'Found Extraction boat icon (inline): {w}x{h} fmt={fmt} size={csize}')

    rgba = decode_texture_chunk(chunk, w, h, fmt)
    out_path = DATA_DIR / 'icons' / 'Img_Map_Mark_GrabEgg_Extraction.png'
    out_path.parent.mkdir(parents=True, exist_ok=True)
    Image.fromarray(rgba).save(out_path, format='PNG', optimize=True)
    sha = hashlib.sha256(out_path.read_bytes()).hexdigest()
    print(f'Saved {out_path} ({out_path.stat().st_size:,} B, {w}x{h}, sha256={sha[:16]}...)')
    return out_path, sha


def update_outer_json(names, polys, crop_rects):
    oi_path = DATA_DIR / 'outer-island.json'
    oi = json.loads(oi_path.read_text(encoding='utf-8'))

    boat_px_by_id = {}
    for b in oi['boats']:
        px = world_to_crop_pixel(b['position'][0], b['position'][2])
        b['pixel'] = px
        boat_px_by_id[b['spawnerId']] = px

    for a in oi['areas']:
        aid = int(a['areaId'])
        name = names[aid]
        x0, y0, x1, y1 = crop_rects[aid]
        lw, lh = x1 - x0, y1 - y0
        ep = world_to_crop_pixel(a['entrance'][0], a['entrance'][2])
        xp = world_to_crop_pixel(a['exit'][0], a['exit'][2])
        bp = boat_px_by_id[a['nearestFrontBoat']]
        lep = [round(ep[0] - x0, 1), round(ep[1] - y0, 1)]
        lxp = [round(xp[0] - x0, 1), round(xp[1] - y0, 1)]
        lbp = [round(bp[0] - x0, 1), round(bp[1] - y0, 1)]
        for label, pt in (('entrance', lep), ('exit', lxp), ('boat', lbp)):
            assert 20 <= pt[0] <= lw - 20 and 20 <= pt[1] <= lh - 20, (
                f'area {aid} {label} {pt} too close to border of {lw}x{lh}'
            )
        a['name'] = name
        a['image'] = f'maps/outer_{aid}.webp'
        a['entrancePixel'] = ep
        a['exitPixel'] = xp
        a['bounds'] = [float(x0), float(y0), float(x1), float(y1)]
        a['localSize'] = [lw, lh]
        a['localEntrancePixel'] = lep
        a['localExitPixel'] = lxp
        a['localBoatPixel'] = lbp
        a['localPolygon'] = [[round(p[0] - x0, 1), round(p[1] - y0, 1)] for p in polys[aid]]

    oi['mapId'] = 3005
    oi['fullSize'] = [FULL_W, FULL_H]
    oi['cropRect'] = [CROP_X0, CROP_Y0, CROP_X1, CROP_Y1]
    oi['size'] = [CROP_W, CROP_H]
    oi['image'] = 'maps/outer_3005.webp'
    oi['boatIcon'] = 'icons/Img_Map_Mark_GrabEgg_Extraction.png'

    oi_path.write_text(json.dumps(oi, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f'Updated {oi_path}:')
    for a in oi['areas']:
        print(f'  area {a["areaId"]} ({a["name"]}): ent={a["entrancePixel"]} ext={a["exitPixel"]} bounds={a["bounds"]}')


if __name__ == '__main__':
    names, polys = load_official_outer_polygons_and_names()
    _, crop_rects = extract_outer_map(names, polys)
    extract_boat_icon()
    update_outer_json(names, polys, crop_rects)
