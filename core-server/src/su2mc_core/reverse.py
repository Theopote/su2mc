"""Bounded voxel surface extraction; winding is outward in Minecraft XYZ."""
from collections import defaultdict
from .palette import CATALOG

MAX_RADIUS = 16
MAX_FACES = 12000


def mesh_area(data):
    radius = data['radius']
    if type(radius) is not int or not 1 <= radius <= MAX_RADIUS:
        raise ValueError('Export radius must be 1–16')
    rows = data['blocks']
    if not isinstance(rows, list) or len(rows) > (2*radius+1)**3:
        raise ValueError('Too many export blocks')
    cells = {}
    seen = set()
    omitted = 0
    for row in rows:
        p = row['pos']
        if not isinstance(p, list) or len(p) != 3 or any(type(v) is not int or abs(v) > radius for v in p):
            raise ValueError('Export position outside bounds')
        key = tuple(p)
        if key in seen:
            raise ValueError('Duplicate export position')
        seen.add(key)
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
                raise ValueError('Export exceeds 12,000 merged faces; reduce radius')
    materials = {block: list(CATALOG[block]['rgb']) for block, _ in cells.values()}
    return {'radius': radius, 'faces': faces, 'materials': materials,
            'stats': {'blocks': len(cells), 'exposed_faces': exposed, 'merged_faces': len(faces), 'omitted': omitted}}
