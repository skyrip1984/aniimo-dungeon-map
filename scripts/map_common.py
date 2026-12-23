"""Minimal shared dungeon data, portal geometry, and raster floor helpers."""
import heapq
import itertools
import json
import math
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / 'exports/grab-eggs-data'

CATEGORIES = {
    'egg': '蛋巢', 'chest_gold': '金色宝箱', 'chest_glass': '琉璃宝箱',
    'stellarys_boss': '首领级幽黯星法师', 'rock_boss': '头目级岩球郎', 'raye_boss': '雷雨蓬蓬羊头目',
    'entrance': '入口', 'exit': '出口',
    'key_orange': '橙色钥匙标记', 'key_random': '随机钥匙口', 'challenge': '限时挑战',
}
# 2011/51001/51002 share the glass-chest reward tables; 2004/2007/2010/50001 share gold-chest reward tables.
CHEST_CATEGORIES = {
    2004: 'chest_gold', 2007: 'chest_gold',
    2010: 'chest_gold', 50001: 'chest_gold',
    2011: 'chest_glass', 51001: 'chest_glass', 51002: 'chest_glass',
}
UPPER_FLOOR_MIN_Y = 3.0

DEFAULT_VIEW = dict(mapImageScale=1.58, pixelsPerMapPixel1080=.63158)
STEP = 8


def display_pins(pins):
    result = []
    for pin in pins:
        category = CHEST_CATEGORIES.get(pin.get('typeId')) if pin['category'] == 'chest' else pin['category']
        if category not in CATEGORIES:
            continue
        item = dict(pin, category=category)
        if pin['category'] == 'chest':
            item.update(
                name=CATEGORIES[category],
                originalName=pin['name'],
                floor=2 if pin['world'][1] >= UPPER_FLOOR_MIN_Y else 1,
            )
        result.append(item)
    return result


def active_map_ids(source=SOURCE):
    pool = json.loads((source / 'map-pool.json').read_text(encoding='utf8'))
    ids = sorted({mid for difficulty in ('5', '6') for mid in pool['entries'][difficulty]})
    assert ids == pool['mapIds'] and ids
    return ids


def display_icons(catalog):
    categories = {k: v for k, v in catalog['categories'].items() if k in CATEGORIES}
    if 'key_orange' in categories:
        categories['key_random'] = categories['key_orange']
    for category, type_id in [('chest_gold', 2010), ('chest_glass', 2011)]:
        rewards = catalog['rewardTypes']
        categories[category] = rewards.get(str(type_id), rewards.get(type_id))
        assert categories[category] in catalog['assets']
    return dict(categories=categories, assets={k: {'image': v['image']} for k, v in catalog['assets'].items()})


def portal_geometry(record, map_image_scale=None):
    """Coordinates stay in the original map's pixels; never screen pixels."""
    anchors = {}
    for kind in ('entrance', 'exit'):
        pins = [p for p in record['pins'] if p['category'] == kind
                and p['provenance'] == 'scene_reference']
        if len(pins) != 1:
            return None
        anchors[kind] = pins[0]['pixel']
    dx, dy = (anchors['exit'][i] - anchors['entrance'][i] for i in range(2))
    distance = math.hypot(dx, dy)
    scales = list(map_image_scale.values()) if map_image_scale else []
    calibrated = bool(scales) and math.isclose(min(scales), DEFAULT_VIEW['mapImageScale'], abs_tol=1e-6)
    return dict(
        **anchors,
        distance=round(distance, 4),
        angleDegrees=round(math.degrees(math.atan2(dy, dx)), 4),
        defaultDistance1080=round(distance * DEFAULT_VIEW['pixelsPerMapPixel1080'], 4) if calibrated else None,
    )


class Floor:
    """Raster walkability approximation on the visible dungeon floor."""

    def __init__(self, image, step=STEP, threshold=100, coverage=5):
        self.step = step
        self.width, self.height = (n // step for n in image.size)
        rgba = image.convert('RGBA')
        pixels = rgba.load()
        self.walkable = set()
        for y in range(self.height):
            for x in range(self.width):
                samples = [pixels[x * step + dx, y * step + dy]
                           for dx, dy in itertools.product((2, 4, 6), repeat=2)]
                floor = sum(a > 180 and (r * 299 + g * 587 + b * 114) / 1000 > threshold
                            for r, g, b, a in samples)
                if floor >= coverage:
                    self.walkable.add(y * self.width + x)
        self._neighbors = {node: tuple(self._edges(node)) for node in self.walkable}
        self._searches = {}

    def pixel(self, node):
        return [(node % self.width) * self.step + self.step // 2,
                (node // self.width) * self.step + self.step // 2]

    def snap(self, pixel, max_distance=56):
        x, y = (round((v - self.step // 2) / self.step) for v in pixel)
        radius = math.ceil(max_distance / self.step)
        choices = [
            gy * self.width + gx
            for gy in range(max(0, y - radius), min(self.height, y + radius + 1))
            for gx in range(max(0, x - radius), min(self.width, x + radius + 1))
            if gy * self.width + gx in self.walkable
        ]
        node = min(choices, key=lambda n: math.dist(pixel, self.pixel(n))) if choices else None
        if node is None or math.dist(pixel, self.pixel(node)) > max_distance:
            raise ValueError(f'Point is too far from a visible floor: {pixel}')
        return node

    def _edges(self, node):
        x, y = node % self.width, node // self.width
        for dx, dy in itertools.product((-1, 0, 1), repeat=2):
            if not (dx or dy) or not (0 <= x + dx < self.width and 0 <= y + dy < self.height):
                continue
            other = (y + dy) * self.width + x + dx
            if other not in self.walkable:
                continue
            if dx and dy and (y * self.width + x + dx not in self.walkable or
                              (y + dy) * self.width + x not in self.walkable):
                continue
            yield other, self.step * math.hypot(dx, dy)

    def distances(self, start):
        if start in self._searches:
            return self._searches[start]
        distances, parents, heap = {start: 0.}, {}, [(0., start)]
        while heap:
            cost, node = heapq.heappop(heap)
            if cost > distances[node]:
                continue
            for other, distance in self._neighbors[node]:
                new = cost + distance
                if new < distances.get(other, math.inf):
                    distances[other], parents[other] = new, node
                    heapq.heappush(heap, (new, other))
        self._searches[start] = distances, parents
        return distances, parents

    @staticmethod
    def path(start, end, parents):
        path = [end]
        while path[-1] != start:
            if path[-1] not in parents:
                raise ValueError('No continuous visible-floor path')
            path.append(parents[path[-1]])
        return path[::-1]
