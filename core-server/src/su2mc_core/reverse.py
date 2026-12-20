"""Bounded voxel surface extraction; winding is outward in Minecraft XYZ."""
from collections import defaultdict
from array import array
from .palette import CATALOG

MAX_RADIUS = 64
MAX_FACES = 100000
MAX_RUNS = 500000
MAX_EXPOSED_FACES = 2000000



class VoxelGrid:
    """Compact bounded grid: a 129-cube uses about 4 MiB of voxel storage."""
    def __init__(self, radius, y_min=None):
        self.radius = radius
        self.y_min = -radius if y_min is None else y_min
        self.y_max = self.y_min + 2 * radius
        self.side = 2 * radius + 1
        self.codes = array('H', [0]) * (self.side ** 3)
        self.palette = [None]; self.ids = {}; self.count = 0
    def index(self, p):
        return (p[0] + self.radius) + (p[1] - self.y_min) * self.side + (p[2] + self.radius) * self.side ** 2
    def __setitem__(self, p, value):
        if value not in self.ids:
            self.ids[value] = len(self.palette); self.palette.append(value)
        idx = self.index(p)
        if self.codes[idx] == 0:
            self.count += 1
        self.codes[idx] = self.ids[value]
    def get(self, p):
        if abs(p[0]) > self.radius or abs(p[2]) > self.radius or not (self.y_min <= p[1] <= self.y_max):
            return None
        return self.palette[self.codes[self.index(p)]]
    def items(self):
        side = self.side; r = self.radius; y0 = self.y_min
        for index, code in enumerate(self.codes):
            if code:
                yield (index % side - r, (index // side) % side + y0, index // side ** 2 - r), self.palette[code]
    def values(self):
        return self.palette[1:]
    def __len__(self): return self.count


def mesh_area(data):
    radius = data['radius']
    if type(radius) is not int or not 1 <= radius <= MAX_RADIUS:
        raise ValueError('Export radius must be 1–64')
    y_min = data.get('y_min', -radius)
    if type(y_min) is not int or not -radius <= y_min <= 0:
        raise ValueError('Export y_min must be between -radius and 0')
    y_max = y_min + 2 * radius
    if 'runs' in data:
        palette = data['palette']; runs = data['runs']
        side = 2*radius+1; total = side**3
        if not isinstance(palette,list) or len(palette)>2*len(CATALOG) or not isinstance(runs,list) or len(runs)>MAX_RUNS:
            raise ValueError(f'Export palette or runs exceed limits (max {MAX_RUNS:,} runs)')
        for entry in palette:
            if entry['block'] not in CATALOG or CATALOG[entry['block']]['air'] or type(entry['opaque']) is not bool:
                raise ValueError('Invalid export palette')
        def decode():
            previous_end = 0
            for run in runs:
                if not isinstance(run,list) or len(run)!=3 or any(type(v) is not int for v in run):
                    raise ValueError('Invalid export run')
                start,length,material = run
                if start<previous_end or length<1 or start+length>total or not 0<=material<len(palette):
                    raise ValueError('Export run outside bounds or overlapping')
                for index in range(start,start+length):
                    yield {**palette[material], 'pos':[index%side-radius,(index//side)%side+y_min,index//(side*side)-radius]}
                previous_end = start+length
        rows = decode()
    else:
        rows = data['blocks']
    if 'runs' not in data and (not isinstance(rows, list) or len(rows) > (2*radius+1)**3):
        raise ValueError('Too many export blocks')
    cells = VoxelGrid(radius, y_min=y_min)
    seen = set()
    omitted = 0
    for row in rows:
        p = row['pos']
        if (not isinstance(p, list) or len(p) != 3 or any(type(v) is not int for v in p)
                or abs(p[0]) > radius or abs(p[2]) > radius or not (y_min <= p[1] <= y_max)):
            raise ValueError('Export position outside bounds')
        key = tuple(p)
        if 'runs' not in data and key in seen:
            raise ValueError('Duplicate export position')
        if 'runs' not in data: seen.add(key)
        block = row['block']
        entry = CATALOG.get(block)
        if entry is None or entry['air']:
            raise ValueError('Unknown export block')
        if type(row['opaque']) is not bool:
            raise ValueError('Invalid occlusion flag')
        if entry['rgb'] is None:
            omitted += 1
            continue
        cells[key] = (block, row['opaque'])
    masks = defaultdict(dict)
    exposed = 0
    for p, (block, opaque) in cells.items():
        for axis in range(3):
            # Cyclic axes guarantee u cross v = positive normal.
            u, v = (axis+1) % 3, (axis+2) % 3
            for sign in (-1, 1):
                neighbor = list(p); neighbor[axis] += sign
                other = cells.get(tuple(neighbor))
                if other and ((opaque and other[1]) or other[0] == block):
                    continue
                plane = p[axis] + (sign == 1)
                masks[(axis, sign, plane, block)][(p[u], p[v])] = True
                exposed += 1
                if exposed > MAX_EXPOSED_FACES:
                    raise ValueError(f"Export exceeds {MAX_EXPOSED_FACES:,} exposed faces; reduce radius")
    faces = []
    for (axis, sign, plane, block), mask in sorted(masks.items()):
        u, v = (axis+1) % 3, (axis+2) % 3
        # Scan a bounded grid once; removed cells are never revisited as faces.
        for x, y in sorted(mask, key=lambda p: (p[1], p[0])):
            if (x, y) not in mask:
                continue
            width = 1
            while (x+width, y) in mask:
                width += 1
            height = 1
            while all((xx, y+height) in mask for xx in range(x, x+width)):
                height += 1
            for yy in range(y, y+height):
                for xx in range(x, x+width):
                    del mask[(xx, yy)]
            points = []
            for xx, yy in ((x,y), (x+width,y), (x+width,y+height), (x,y+height)):
                point = [0,0,0]; point[axis] = plane; point[u] = xx; point[v] = yy
                points.append(point)
            if sign == -1:
                points.reverse()
            faces.append({'points': points, 'block': block})
            if len(faces) > MAX_FACES:
                raise ValueError(f'Export exceeds {MAX_FACES:,} merged faces; reduce radius')
    materials = {block: list(CATALOG[block]['rgb']) for block, _ in cells.values()}
    return {'radius': radius, 'y_min': y_min, 'faces': faces, 'materials': materials,
            'stats': {'blocks': len(cells), 'exposed_faces': exposed, 'merged_faces': len(faces), 'omitted': omitted}}
