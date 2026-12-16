"""Deterministic surface voxelizer; no native dependencies needed."""

from math import ceil, floor, isfinite
import time


def connected_components(positions):
    """Partition voxel positions into 6-connected components (stable order).

    Each component is a list of ``(x, y, z)`` tuples. Components are sorted by
    their minimum position so unit ids stay deterministic across runs.
    """
    remaining = {tuple(p) for p in positions}
    components = []
    while remaining:
        start = remaining.pop()
        stack = [start]
        component = [start]
        while stack:
            x, y, z = stack.pop()
            for neighbor in (
                (x + 1, y, z), (x - 1, y, z),
                (x, y + 1, z), (x, y - 1, z),
                (x, y, z + 1), (x, y, z - 1),
            ):
                if neighbor in remaining:
                    remaining.discard(neighbor)
                    stack.append(neighbor)
                    component.append(neighbor)
        components.append(component)
    components.sort(key=lambda cells: min(cells))
    return components


def assign_unit_ids(instance_key, positions):
    """Map each position to ``{instance_key}#{component_index}``."""
    key = str(instance_key)
    units = {}
    for index, component in enumerate(connected_components(positions)):
        unit_id = f"{key}#{index}"
        for pos in component:
            units[pos] = unit_id
    return units


def vector(value, length):
    if not isinstance(value, list) or len(value) != length:
        raise ValueError(f"Expected {length} numbers")
    if any(type(v) not in (int, float) or not isfinite(v) for v in value):
        raise ValueError("Coordinates must be finite numbers within limits")
    return value


def validate_mesh(mesh):
    vertices, triangles = mesh["vertices"], mesh["triangles"]
    if not isinstance(vertices, list) or not isinstance(triangles, list):
        raise ValueError("Mesh arrays required")
    for v in vertices:
        vector(v, 3)
    for tri in triangles:
        if not isinstance(tri, list) or len(tri) != 3:
            raise ValueError("Triangles must have three indices")
        if any(type(i) is not int or not 0 <= i < len(vertices) for i in tri):
            raise ValueError("Invalid triangle index")


def sub(a, b):
    return tuple(x - y for x, y in zip(a, b))


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def cross(a, b):
    return (a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0])


def _prepare_triangle_sat(triangle):
    """Precompute triangle-invariant SAT axes and half-box radii."""
    p0, p1, p2 = triangle
    e0 = (p1[0] - p0[0], p1[1] - p0[1], p1[2] - p0[2])
    e1 = (p2[0] - p1[0], p2[1] - p1[1], p2[2] - p1[2])
    e2 = (p0[0] - p2[0], p0[1] - p2[1], p0[2] - p2[2])
    normal = cross(e0, e1)
    raw_axes = [
        (1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0),
        normal,
        (0.0, -e0[2], e0[1]), (e0[2], 0.0, -e0[0]), (-e0[1], e0[0], 0.0),
        (0.0, -e1[2], e1[1]), (e1[2], 0.0, -e1[0]), (-e1[1], e1[0], 0.0),
        (0.0, -e2[2], e2[1]), (e2[2], 0.0, -e2[0]), (-e2[1], e2[0], 0.0),
    ]
    prepared = []
    for ax, ay, az in raw_axes:
        if ax * ax + ay * ay + az * az < 1e-24:
            continue
        radius = 0.5 * (abs(ax) + abs(ay) + abs(az)) + 1e-10
        d0 = p0[0] * ax + p0[1] * ay + p0[2] * az
        d1 = p1[0] * ax + p1[1] * ay + p1[2] * az
        d2 = p2[0] * ax + p2[1] * ay + p2[2] * az
        lo = d0 if d0 < d1 else d1
        if d2 < lo:
            lo = d2
        hi = d0 if d0 > d1 else d1
        if d2 > hi:
            hi = d2
        prepared.append((ax, ay, az, lo - radius, hi + radius))
    return prepared


def _intersects_prepared(prepared, cell):
    cx = cell[0] + 0.5
    cy = cell[1] + 0.5
    cz = cell[2] + 0.5
    for ax, ay, az, lo_minus_r, hi_plus_r in prepared:
        center_proj = cx * ax + cy * ay + cz * az
        if lo_minus_r > center_proj or hi_plus_r < center_proj:
            return False
    return True


def intersects(triangle, cell):
    """Triangle/unit box SAT (box axes, triangle normal, nine cross axes)."""
    return _intersects_prepared(_prepare_triangle_sat(triangle), cell)


def transformed_points(mesh, matrix, scale, origin, anchor):
    vector(matrix, 16)
    if matrix[12:] != [0, 0, 0, 1]:
        raise ValueError("Only affine transforms are supported")
    points = []
    for v in mesh["vertices"]:
        p = [sum(matrix[r*4+i] * v[i] for i in range(3)) + matrix[r*4+3] - origin[r] for r in range(3)]
        point = (anchor[0]+scale*p[0], anchor[1]+scale*p[2], anchor[2]-scale*p[1])
        if any(not isfinite(point[i]) or abs(point[i]) > 30_000_000 for i in range(3)):
            raise ValueError("Model extends beyond Minecraft world coordinates")
        points.append(point)
    return points


def voxelize(mesh, matrix, scale, origin, anchor, budget=None, with_triangles=False,
             cancel=None, deadline=None, probes=None):
    points = transformed_points(mesh, matrix, scale, origin, anchor)
    if not points:
        return {} if with_triangles else set()
    # Outer bounds are half-open; a perfectly planar mesh still occupies one layer.
    low = [floor(min(p[i] for p in points) + 1e-9) for i in range(3)]
    high = [max(low[i], ceil(max(p[i] for p in points) - 1e-9)-1) for i in range(3)]
    occupied = {} if with_triangles else set()
    def _check_cancel_deadline():
        if cancel is not None and cancel.is_set():
            raise ValueError("Voxel computation cancelled")
        if deadline is not None and time.monotonic() >= deadline:
            raise TimeoutError("Voxel computation timed out; reduce the model size or scale")

    def _charge_budget():
        _check_cancel_deadline()
        if probes is not None:
            probes[0] += 1
        if budget is not None:
            budget[0] -= 1
            if budget[0] < 0:
                raise ValueError('Voxel work limit exceeded; reduce the model or scale')

    for triangle_index, indices in enumerate(mesh["triangles"]):
        # D9P-01: cancel/budget/deadline before per-triangle span work (not only innermost z).
        _charge_budget()
        tri = [points[i] for i in indices]
        normal = cross(sub(tri[1], tri[0]), sub(tri[2], tri[0]))
        if normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2] < 1e-20:
            continue
        ranges = []
        for i in range(3):
            first = min(high[i], max(low[i], floor(min(p[i] for p in tri) + 1e-9)))
            last = min(high[i], max(first, ceil(max(p[i] for p in tri) - 1e-9)-1))
            ranges.append(range(first, last+1))
        # Project along the dominant normal: visit a thin plane slab rather
        # than the whole 3D bounding box of a large sloping triangle.
        axis = max(range(3), key=lambda i: abs(normal[i]))
        u,v = (axis+1)%3,(axis+2)%3
        constant = dot(normal,tri[0])
        prepared_sat = _prepare_triangle_sat(tri)
        # Nested ranges avoid itertools.product materializing large span caches.
        for x in ranges[u]:
            for y in ranges[v]:
                _check_cancel_deadline()
                heights = [(constant-normal[u]*xx-normal[v]*yy)/normal[axis]
                           for xx in (x,x+1) for yy in (y,y+1)]
                first = max(ranges[axis].start, floor(min(heights)-1e-9))
                last = min(ranges[axis].stop-1, floor(max(heights)+1e-9))
                # R10-05: avoid double-counting budget on non-empty z spans; still charge empty columns.
                if first > last:
                    _charge_budget()
                    continue
                for z in range(first,last+1):
                    _charge_budget()
                    cell = [0,0,0]; cell[u]=x; cell[v]=y; cell[axis]=z; cell=tuple(cell)
                    if cell not in occupied and _intersects_prepared(prepared_sat, cell):
                        if with_triangles: occupied[cell]=triangle_index
                        else: occupied.add(cell)
    return occupied
