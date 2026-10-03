"""Bounded, deterministic surface voxelizer; no native dependencies needed."""

from itertools import product
from math import ceil, floor, isfinite

MAX_VOXELS = 100_000
MAX_TESTS = 2_000_000
MAX_TRIANGLES = 50_000


def vector(value, length):
    if not isinstance(value, list) or len(value) != length:
        raise ValueError(f"Expected {length} numbers")
    if any(type(v) not in (int, float) or not isfinite(v) or abs(v) > 1e9 for v in value):
        raise ValueError("Coordinates must be finite numbers within limits")
    return value


def validate_mesh(mesh):
    vertices, triangles = mesh["vertices"], mesh["triangles"]
    if not isinstance(vertices, list) or not isinstance(triangles, list):
        raise ValueError("Mesh arrays required")
    if len(vertices) > 150_000 or len(triangles) > MAX_TRIANGLES:
        raise ValueError("Mesh too large for preview; reduce selection or resolution")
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


def intersects(triangle, cell):
    """Triangle/unit box SAT (box axes, triangle normal, nine cross axes)."""
    points = [sub(p, tuple(c + 0.5 for c in cell)) for p in triangle]
    edges = [sub(points[(i+1) % 3], points[i]) for i in range(3)]
    basis = [(1, 0, 0), (0, 1, 0), (0, 0, 1)]
    axes = basis + [cross(edges[0], edges[1])]
    axes += [cross(e, axis) for e in edges for axis in basis]
    for axis in axes:
        if dot(axis, axis) < 1e-24:
            continue
        projections = [dot(p, axis) for p in points]
        radius = 0.5 * sum(abs(v) for v in axis)
        if min(projections) > radius + 1e-10 or max(projections) < -radius - 1e-10:
            return False
    return True


def voxelize(mesh, matrix, scale, origin, anchor, budget=None, with_triangles=False):
    vector(matrix, 16)
    if matrix[12:] != [0, 0, 0, 1]:
        raise ValueError("Only affine transforms are supported")
    budget = budget if budget is not None else [MAX_TESTS]
    points = []
    for v in mesh["vertices"]:
        p = [sum(matrix[r*4+i] * v[i] for i in range(3)) + matrix[r*4+3] - origin[r] for r in range(3)]
        points.append((anchor[0]+scale*p[0], anchor[1]+scale*p[2], anchor[2]-scale*p[1]))
        if any(not isfinite(points[-1][i]) or abs(points[-1][i]-anchor[i]) > 257 for i in range(3)):
            raise ValueError("Mesh exceeds preview's 256-block anchor range")
    if not points:
        return {} if with_triangles else set()
    # Outer bounds are half-open; a perfectly planar mesh still occupies one layer.
    low = [floor(min(p[i] for p in points) + 1e-9) for i in range(3)]
    high = [max(low[i], ceil(max(p[i] for p in points) - 1e-9)-1) for i in range(3)]
    occupied = {} if with_triangles else set()
    for triangle_index, indices in enumerate(mesh["triangles"]):
        tri = [points[i] for i in indices]
        if dot(cross(sub(tri[1], tri[0]), sub(tri[2], tri[0])), cross(sub(tri[1], tri[0]), sub(tri[2], tri[0]))) < 1e-20:
            continue
        ranges = []
        for i in range(3):
            first = min(high[i], max(low[i], floor(min(p[i] for p in tri) + 1e-9)))
            last = min(high[i], max(first, ceil(max(p[i] for p in tri) - 1e-9)-1))
            ranges.append(range(first, last+1))
        tests = len(ranges[0])*len(ranges[1])*len(ranges[2])
        budget[0] -= tests
        if budget[0] < 0:
            raise ValueError("Voxel work limit exceeded; reduce resolution or selection")
        for cell in product(*ranges):
            if cell not in occupied and intersects(tri, cell):
                if with_triangles:
                    occupied[cell] = triangle_index
                else:
                    occupied.add(cell)
                if len(occupied) > MAX_VOXELS:
                    raise ValueError("Voxel limit exceeded")
    return occupied
