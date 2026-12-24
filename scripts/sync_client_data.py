"""Grade-A offline sync from the local PC client's LuaScripts.xdf (pmdata.bin).

Never modifies game files or executes game code.
Fixes S2 missing random key-room entrances (sandBoxConfigType == 9 && sandBoxLevel == 1),
refreshes S2 chests (50001 / 51001 / 51002), marks tide-flooded rooms (sandBoxTag == 1),
updates map-pool.json / difficulty.json / source-tables.json / maps/*.json,
and exports exact outer-island (Scene.3005) portal-to-boat distances to outer-island.json.
"""
import argparse
from collections import Counter, defaultdict
import hashlib
import json
import math
from pathlib import Path
import zipfile

from pmdata import DEFAULT_ARCHIVE, MEMBER, PMData, plain

ROOT = Path(__file__).resolve().parent.parent
DATA_DIR = ROOT / 'exports/grab-eggs-data'
DIFFICULTIES = {5: '恶梦', 6: '混沌'}
BOSS_TYPES = {
    11001200090: 'stellarys_boss',
    11080000101: 'rock_boss',
    11026200090: 'raye_boss',
}
MARK_CATEGORIES = {
    1009: 'entrance',
    1008: 'exit',
    1996: 'key_blue',
    1997: 'key_purple',
    1998: 'key_orange',
    1999: 'challenge',
}
TIDE_PREFABS = {'$Level_Room_30_016.prefab'}
# Approximate outer-island sprint + terrain detour factor from straight-line distance
OUTER_FRONT_BASE_SEC = 10
OUTER_BACK_BASE_SEC = 12
OUTER_SPEED_MPS = 5.5


def vector(t):
    return [t[k] for k in range(1, len(t) + 1)]


def world_position(local, room):
    x, y, z = vector(local)
    ox, oy, oz = vector(room['position'])
    theta = math.radians(room['yaw'])
    c, s = math.cos(theta), math.sin(theta)
    return [x * c + z * s + ox, y + oy, -x * s + z * c + oz]


def calibration(scene):
    a, b = vector(scene['PointAPositon']), vector(scene['PointBPosition'])
    ma, mb = vector(scene['MapAPosition']), vector(scene['MapBPosition'])
    return dict(
        worldA=a,
        worldB=b,
        mapA=ma,
        mapB=mb,
        scaleX=(mb[0] - ma[0]) / (b[0] - a[0]),
        scaleZ=(mb[1] - ma[1]) / (b[1] - a[1]),
    )


def world_to_pixel(world, cal):
    return [
        (world[0] - cal['worldA'][0]) * cal['scaleX'] + cal['mapA'][0],
        -((world[2] - cal['worldA'][1]) * cal['scaleZ'] + cal['mapA'][1]),
    ]


def instance_id(room_id, source_id):
    return (int(source_id) % 2147483647) * 100 + room_id


def scrub(value):
    if isinstance(value, dict):
        return {k: scrub(v) for k, v in value.items() if k not in ('ownerInfo', 'descriptionEditor')}
    return value


def dump(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def sync(archive_path):
    archive_path = Path(archive_path)
    pm = PMData(archive_path)
    root = pm.root

    with zipfile.ZipFile(archive_path) as z:
        pmdata_sha = hashlib.sha256(z.read(MEMBER)).hexdigest()
        ti_cn = json.loads(z.read('xfs/luascripts/Data/I18N/NewTextMap_zh_CN.json'))
        tb_cn = z.read('xfs/luascripts/Data/I18N/Compress_zh_CN.bin')

    def loc_cn(key):
        entry = ti_cn.get(str(key))
        return tb_cn[entry[0]:entry[0] + entry[1]].decode('utf-8') if entry else str(key)

    # 1. Update map-pool.json
    rows = root['rob_egg_born_data'][3005]['DungeonList']
    entries = {str(d): list(rows[d].values()) for d in (5, 6)}
    map_ids = sorted({mid for vals in entries.values() for mid in vals})
    assert map_ids and all(mid in root['scene_data'] for mid in map_ids), 'Missing scene_data for pooled map!'
    assert entries['5'] == entries['6'], 'Nightmare and Chaos pools diverged!'
    dump(DATA_DIR / 'map-pool.json', dict(
        sourceTable='rob_egg_born_data[3005].DungeonList',
        pmdataSha256=pmdata_sha,
        entries=entries,
        mapIds=map_ids,
    ))

    # 2. Update difficulty.json (preserve existing metadata keys)
    diff_path = DATA_DIR / 'difficulty.json'
    diff_obj = json.loads(diff_path.read_text(encoding='utf-8')) if diff_path.exists() else {}
    reward_rules = {
        k: plain(v) for k, v in root['digong_reward_data'].items()
        if k.startswith(('Nightmare-', 'Chaos-'))
    }
    difficulty_records = {str(k): plain(root['dungeon_difficult_level_data'][3005][k]) for k in DIFFICULTIES}
    diff_obj['difficulties'] = {str(k): v for k, v in DIFFICULTIES.items()}
    diff_obj['records'] = difficulty_records
    diff_obj['rewardRules'] = reward_rules
    dump(diff_path, diff_obj)

    # 3. Load icon catalog for iconKey lookup
    icon_catalog = json.loads((DATA_DIR / 'marker-icons.json').read_text(encoding='utf-8'))

    def reward_icon(type_id):
        rt = icon_catalog['rewardTypes']
        return rt.get(str(type_id), rt.get(type_id, 'UI_Icon_MarkPoint_Chest.png'))

    def mark_icon(type_id):
        mt = icon_catalog['markTypes']
        return mt.get(str(type_id), mt.get(type_id, icon_catalog['categories'].get(MARK_CATEGORIES[type_id])))

    # 4. Index Scene.10000 source tables
    sandboxes = root['Scene.10000.scene_sandbox_data']
    entities = root['Scene.10000.scene_entity_data']
    spawners = root['Scene.10000.scene_spawner_data']
    marks = root['Scene.10000.scene_mark_point_data']
    chest_types = root['rob_egg_chest_data']
    puppets = root['puppet_data']
    mark_types = root['default_map_mark_data']
    template_rooms = root['Scene.10000.scene_room_data']

    monster_types = {}
    for entity in entities.values():
        if entity['subType'] != 'Puppet':
            continue
        tid = int(entity['idInType'])
        cfg = puppets.get(tid, {})
        if tid in BOSS_TYPES and cfg.get('monsterType') == 2:
            monster_types[tid] = cfg
    assert set(monster_types) == set(BOSS_TYPES), f'Missing boss types: {set(BOSS_TYPES) - set(monster_types)}'

    templates_by_prefab = defaultdict(list)
    for tid, template in template_rooms.items():
        templates_by_prefab[template['resId']].append((tid, set(template['sandboxIds'].values())))

    entities_by_sb, marks_by_sb, monsters_by_sb = defaultdict(list), defaultdict(list), defaultdict(list)
    for entity_id, entity in entities.items():
        if entity['subType'] == 'ResourceBox':
            entities_by_sb[entity['sandboxId']].append((entity_id, entity))
        elif entity['subType'] == 'Puppet' and int(entity['idInType']) in monster_types:
            monsters_by_sb[entity['sandboxId']].append((entity_id, entity))
    for mark_id, mark in marks.items():
        if mark['markConfigId'] in MARK_CATEGORIES:
            marks_by_sb[mark['sandboxId']].append((mark_id, mark))

    old_st_path = DATA_DIR / 'source-tables.json'
    old_st = json.loads(old_st_path.read_text(encoding='utf-8')) if old_st_path.exists() else {}
    used_sandbox_ids = set()
    outside_pins = []
    discovered_bosses = set()

    print(f'Synced pmdata.bin sha256={pmdata_sha[:16]}... ({len(map_ids)} maps)')
    print(f'{"Map":>6} | {"Gold(old->new)":>14} | {"Glass(old->new)":>15} | {"KeyFix":>6} | {"KeyRnd":>6} | {"TideRm":>6}')
    print('-' * 72)

    key_random_icon = icon_catalog['categories']['key_orange']
    aisle_room_type = int(diff_obj.get('roomTypes', {}).get('Aisle', 2))

    for map_id in map_ids:
        map_path = DATA_DIR / 'maps' / f'{map_id}.json'
        old_rec = json.loads(map_path.read_text(encoding='utf-8'))
        old_gold = sum(1 for p in old_rec['pins'] if p.get('category') == 'chest' and p.get('typeId') in (2004, 2007, 2010))
        old_glass = sum(1 for p in old_rec['pins'] if p.get('category') == 'chest' and p.get('typeId') == 2011)

        scene = root['scene_data'][map_id]
        rooms = root[f'Scene.{map_id}.scene_room_data']
        # Only S2 dungeons have random teleported key rooms (sandBoxConfigType == 9 && sandBoxLevel == 2).
        has_random_key_system = any(
            sandboxes.get(sid, {}).get('sandBoxConfigType') == 9
            and sandboxes.get(sid, {}).get('sandBoxLevel') == 2
            for r in rooms.values()
            for sid in r['sandboxIds'].values()
        )
        cal = calibration(scene)
        pins, room_records = [], []
        tide_room_count = 0

        for room_id, room in rooms.items():
            direct_sids = set(room['sandboxIds'].values())
            ranked = sorted(
                ((len(direct_sids & ids) / len(direct_sids | ids) if (direct_sids | ids) else 1, tid, ids)
                 for tid, ids in templates_by_prefab[room['resId']]),
                key=lambda x: (-x[0], x[1]),
            )
            template_id, supplement = None, set()
            if ranked and ranked[0][0] >= 0.7:
                best = [v for v in ranked if v[0] == ranked[0][0]]
                if all(v[2] == best[0][2] for v in best):
                    template_id, supplement = best[0][1], best[0][2] - direct_sids

            all_sids = sorted(direct_sids | supplement)
            is_tide = (room['resId'] in TIDE_PREFABS) or any(
                sandboxes.get(sid, {}).get('sandBoxTag', 0) == 1 for sid in all_sids
            )
            if is_tide:
                tide_room_count += 1

            room_records.append(dict(
                id=room_id,
                prefab=room['resId'],
                type=room['roomType'],
                depth=room['depth'],
                yaw=room['yaw'],
                position=vector(room['position']),
                pixel=world_to_pixel(vector(room['position']), cal),
                sandboxIds=vector(room['sandboxIds']),
                templateId=template_id,
                supplementalSandboxIds=sorted(supplement),
                isTide=is_tide,
            ))

            for sandbox_id in all_sids:
                if sandbox_id not in sandboxes:
                    continue
                used_sandbox_ids.add(sandbox_id)
                sandbox = sandboxes[sandbox_id]
                config_type = sandbox.get('sandBoxConfigType', 0)
                level = sandbox['sandBoxLevel']
                eligible = [level] if config_type == 4 and level in DIFFICULTIES else [5, 6]
                if config_type == 4 and level not in DIFFICULTIES:
                    continue
                rule_kind = 'hallway' if room['roomType'] == aisle_room_type else 'room'
                group_values = {
                    str(d): reward_rules[f'{name}-{rule_kind}'].get(f'G{level}')
                    for d, name in [(5, 'Nightmare'), (6, 'Chaos')]
                } if config_type == 2 else None

                def base_pin(source_id, position, category, name, source_table):
                    world = world_position(position, room)
                    pixel = world_to_pixel(world, cal)
                    pin = dict(
                        id=f'{map_id}:{room_id}:{source_table}:{source_id}',
                        category=category,
                        name=name,
                        roomId=room_id,
                        sourceId=source_id,
                        instanceId=instance_id(room_id, source_id),
                        sourceTable=source_table,
                        sandboxId=sandbox_id,
                        sandboxInstanceId=instance_id(room_id, sandbox_id),
                        sandboxConfigType=config_type,
                        sandboxLevel=level,
                        graphId=sandbox.get('graphId', 0),
                        difficultyCandidates=eligible,
                        groupConfig=group_values,
                        local=vector(position),
                        world=[round(v, 6) for v in world],
                        pixel=[round(v, 4) for v in pixel],
                        provenance='template_supplement' if sandbox_id in supplement else 'scene_reference',
                        templateId=template_id if sandbox_id in supplement else None,
                        status='candidate',
                        spawnConfirmed=False,
                    )
                    if not (0 <= pixel[0] < 2048 and 0 <= pixel[1] < 2048):
                        outside_pins.append(pin['id'])
                    return pin

                for entity_id, entity in entities_by_sb[sandbox_id]:
                    type_id = int(entity['idInType'])
                    if type_id not in chest_types:
                        continue
                    cfg = chest_types[type_id]
                    category = (
                        'egg' if type_id == 10
                        else 'pot' if cfg['lootboxType'] == 5
                        else 'cache' if 3000 <= type_id < 4000
                        else 'chest'
                    )
                    pin = base_pin(entity_id, entity['position'], category, loc_cn(cfg['name']), 'entity')
                    spawner_id = entity.get('spawnerId', 0)
                    spawner = spawners.get(spawner_id)
                    pin.update(
                        typeId=type_id,
                        iconKey=reward_icon(type_id),
                        quality=cfg['quality'],
                        spawnerId=spawner_id,
                        spawnType=spawner.get('spawnType') if spawner else None,
                        rewardGroups={str(d): plain(cfg.get('rewardGroup', {}).get(d, {})) for d in eligible},
                    )
                    pins.append(pin)

                for entity_id, entity in monsters_by_sb[sandbox_id]:
                    type_id = int(entity['idInType'])
                    discovered_bosses.add(type_id)
                    cfg = monster_types[type_id]
                    category = BOSS_TYPES[type_id]
                    pin = base_pin(entity_id, entity['position'], category, loc_cn(cfg['name']), 'entity')
                    spawner_id = entity.get('spawnerId', 0)
                    spawner = spawners.get(spawner_id)
                    groups = [] if spawner is None else [
                        dict(id=int(gid), weight=group.get('weight'))
                        for gid, group in spawner.get('spawnGroups', {}).items()
                        if entity_id in group.get('spawnIds', {}).values()
                    ]
                    pin.update(
                        typeId=type_id,
                        iconKey=icon_catalog['bosses'][category]['icon'],
                        monsterType=cfg.get('monsterType'),
                        isBoss=cfg.get('monsterType') == 2,
                        spawnerId=spawner_id,
                        spawnType=spawner.get('spawnType') if spawner else None,
                        spawnGroupCandidates=groups,
                    )
                    pins.append(pin)

                for mark_id, mark in marks_by_sb[sandbox_id]:
                    type_id = mark['markConfigId']
                    cfg = mark_types[type_id]
                    pin = base_pin(
                        mark_id, mark['markPosition'], MARK_CATEGORIES[type_id],
                        loc_cn(mark.get('infoTitle', cfg['infoTitle'])), 'mark'
                    )
                    pin.update(typeId=type_id, icon=cfg['icon'], iconKey=mark_icon(type_id))
                    pins.append(pin)

                # Only S2 dungeons (has_random_key_system) spawn random key-room entrances
                # (configType == 9 && level == 1, direct scene references only).
                if (has_random_key_system and sandbox_id not in supplement
                        and config_type == 9 and level == 1 and 'position' in sandbox):
                    pin = base_pin(sandbox_id, sandbox['position'], 'key_random', '随机钥匙口', 'sandbox')
                    pin.update(
                        typeId=9001,
                        iconKey=key_random_icon,
                        sandboxName=str(sandbox.get('name', '')),
                    )
                    pins.append(pin)

        # Verify portal scene_reference pins remain intact
        ent_refs = [p for p in pins if p['category'] == 'entrance' and p['provenance'] == 'scene_reference']
        ext_refs = [p for p in pins if p['category'] == 'exit' and p['provenance'] == 'scene_reference']
        assert len(ent_refs) == 1 and len(ext_refs) == 1, f'Portal check failed for {map_id}: ent={len(ent_refs)} ext={len(ext_refs)}'
        assert len({p['id'] for p in pins}) == len(pins), f'Duplicate pin IDs in {map_id}'

        counts = Counter(p['category'] for p in pins)
        new_gold = sum(1 for p in pins if p['category'] == 'chest' and p.get('typeId') in (2004, 2007, 2010, 50001))
        new_glass = sum(1 for p in pins if p['category'] == 'chest' and p.get('typeId') in (2011, 51001, 51002))
        print(f'{map_id:>6} | {old_gold:>4} -> {new_gold:<4}   | {old_glass:>4} -> {new_glass:<4}    | {counts["key_orange"]:>6} | {counts["key_random"]:>6} | {tide_room_count:>6}')

        updated = dict(old_rec)
        updated['calibration'] = cal
        updated['rooms'] = room_records
        updated['counts'] = dict(counts)
        updated['pins'] = pins
        dump(map_path, updated)

    assert discovered_bosses == set(BOSS_TYPES), f'Unexpected boss types: {discovered_bosses}'
    if outside_pins:
        print(f'WARNING: {len(outside_pins)} pins outside 2048x2048 image bounds: {outside_pins[:10]}')

    # 5. Update source-tables.json scenes & portalConfigs
    old_st['scenes'] = {str(k): scrub(plain(root['scene_data'][k])) for k in map_ids}
    old_st['portalConfigs'] = {str(k): plain(root['digong_config_data'][k]) for k in map_ids}
    dump(old_st_path, old_st)

    # 6. Export outer-island (Scene.3005) exact portal-to-boat distances
    b3005 = plain(root['rob_egg_born_data'][3005])
    m3005 = root['Scene.3005.scene_mark_point_data']
    sp3005 = root['Scene.3005.scene_spawner_data']
    area_names = b3005.get('areaNameIndex', {})

    def pos3(d):
        return [round(float(d[1]), 2), round(float(d[2]), 2), round(float(d[3]), 2)]

    def dist2d(a, b):
        return math.hypot(a[0] - b[0], a[2] - b[2])

    boats = []
    for zid in sorted(b3005['IslandBornDif'][6].keys()):
        zrow = sp3005.get(int(zid))
        if zrow:
            boats.append(dict(spawnerId=int(zid), position=pos3(plain(zrow['position']))))

    areas = []
    for area_id in sorted(b3005['entrance'].keys()):
        ent_id = b3005['entrance'][area_id][1]
        ext_id = b3005['exit'][area_id][1]
        ep = pos3(plain(m3005[ent_id]['markPosition']))
        xp = pos3(plain(m3005[ext_id]['markPosition']))
        b_ent = min(boats, key=lambda b: dist2d(ep, b['position']))
        b_ext = min(boats, key=lambda b: dist2d(xp, b['position']))
        d_ent = round(dist2d(ep, b_ent['position']), 1)
        d_ext = round(dist2d(xp, b_ext['position']), 1)
        areas.append(dict(
            areaId=int(area_id),
            name=loc_cn(area_names.get(area_id, '')),
            entrance=ep,
            exit=xp,
            nearestFrontBoat=b_ent['spawnerId'],
            nearestBackBoat=b_ext['spawnerId'],
            frontBoatMeters=d_ent,
            backBoatMeters=d_ext,
            estFrontSec=OUTER_FRONT_BASE_SEC + round(d_ent / OUTER_SPEED_MPS),
            estBackSec=OUTER_BACK_BASE_SEC + round(d_ext / OUTER_SPEED_MPS),
        ))

    dump(DATA_DIR / 'outer-island.json', dict(
        sourceScene=3005,
        pmdataSha256=pmdata_sha,
        boats=boats,
        areas=areas,
    ))
    print('\nOuter island (Scene.3005) areas exported -> exports/grab-eggs-data/outer-island.json:')
    for a in areas:
        print(f'  Area {a["areaId"]} ({a["name"]}): Front->{a["frontBoatMeters"]}m (~{a["estFrontSec"]}s), Back->{a["backBoatMeters"]}m (~{a["estBackSec"]}s)')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--archive', type=Path, default=Path(DEFAULT_ARCHIVE))
    args = parser.parse_args()
    sync(args.archive)
