"""Programmatic scene fixtures A–D plus configurable building generators."""

from su2mc_core.engine import IDENTITY


def box_mesh(sx=1.0, sy=None, sz=None, color=None):
    """Axis-aligned box; size may be scalar or (sx, sy, sz)."""
    if sy is None and sz is None and isinstance(sx, (list, tuple)):
        sx, sy, sz = sx
    if sy is None:
        sy = sx
    if sz is None:
        sz = sx
    sx, sy, sz = float(sx), float(sy), float(sz)
    colors = [color] * 12 if color is not None else None
    mesh = {
        "vertices": [
            [0, 0, 0], [sx, 0, 0], [sx, sy, 0], [0, sy, 0],
            [0, 0, sz], [sx, 0, sz], [sx, sy, sz], [0, sy, sz],
        ],
        "triangles": [
            [0, 2, 1], [0, 3, 2], [4, 5, 6], [4, 6, 7],
            [0, 1, 5], [0, 5, 4], [1, 2, 6], [1, 6, 5],
            [2, 3, 7], [2, 7, 6], [3, 0, 4], [3, 4, 7],
        ],
    }
    if colors is not None:
        mesh["colors"] = colors
    return mesh


def translated(x=0.0, y=0.0, z=0.0, mesh_id="mesh", color=None):
    matrix = list(IDENTITY)
    matrix[3] = float(x)
    matrix[7] = float(y)
    matrix[11] = float(z)
    item = {"mesh_id": mesh_id, "transform": matrix}
    if color is not None:
        item["color"] = color
    return item


def fixture_a_single_volume():
    """A: single solid volume (~unit cube)."""
    return {
        "name": "A_single",
        "meshes": {"vol": box_mesh(2.0)},
        "instances": {"main": translated(0, 0, 0, "vol")},
    }


def fixture_b_multilayer():
    """B: multilayer stack of boxes (floors)."""
    meshes = {"floor": box_mesh(4.0)}
    instances = {
        f"floor-{i}": translated(0, i * 1.2, 0, "floor")
        for i in range(4)
    }
    return {"name": "B_multilayer", "meshes": meshes, "instances": instances}


def fixture_c_repeated_parts():
    """C: many instances sharing one mesh (columns)."""
    meshes = {"column": box_mesh(0.8)}
    instances = {}
    idx = 0
    for x in range(0, 8, 2):
        for z in range(0, 8, 2):
            instances[f"col-{idx}"] = translated(x, 0, z, "column")
            idx += 1
    return {"name": "C_repeated", "meshes": meshes, "instances": instances}


def fixture_d_building_cluster():
    """D: small building cluster with distinct meshes."""
    meshes = {
        "base": box_mesh(3.0, color=[180, 160, 140]),
        "roof": box_mesh(3.2, color=[120, 40, 40]),
        "tower": box_mesh(1.2, color=[90, 90, 110]),
    }
    instances = {
        "house-a": translated(0, 0, 0, "base"),
        "roof-a": translated(-0.1, 3.0, -0.1, "roof"),
        "house-b": translated(6, 0, 0, "base"),
        "roof-b": translated(5.9, 3.0, -0.1, "roof"),
        "tower": translated(3, 0, 5, "tower"),
        "tower-cap": translated(2.9, 3.5, 4.9, "roof"),
    }
    return {"name": "D_cluster", "meshes": meshes, "instances": instances}


ALL_FIXTURES = (
    fixture_a_single_volume,
    fixture_b_multilayer,
    fixture_c_repeated_parts,
    fixture_d_building_cluster,
)


def generate_building_campus(
    name,
    *,
    buildings_x=2,
    buildings_z=2,
    floors=4,
    width=8.0,
    depth=8.0,
    floor_height=3.0,
    wall_thickness=0.35,
    window_stride=2.0,
):
    """
    Configurable campus: shared floor/wall/window/roof/column meshes with
    overlapping wall/floor contributions. Scale via building/floor counts —
    not by enlarging a single cube.
    """
    meshes = {
        "floor": box_mesh(width, wall_thickness, depth, color=[170, 160, 150]),
        "wall_x": box_mesh(width, floor_height, wall_thickness, color=[200, 200, 205]),
        "wall_z": box_mesh(wall_thickness, floor_height, depth, color=[200, 200, 205]),
        "window": box_mesh(1.0, 1.2, wall_thickness * 0.6, color=[120, 170, 210]),
        "roof": box_mesh(width + 0.4, wall_thickness * 1.2, depth + 0.4, color=[130, 50, 50]),
        "column": box_mesh(0.5, floor_height, 0.5, color=[140, 140, 145]),
    }
    instances = {}
    pitch_x = width + 4.0
    pitch_z = depth + 4.0
    idx = 0
    for bx in range(buildings_x):
        for bz in range(buildings_z):
            ox = bx * pitch_x
            oz = bz * pitch_z
            for story in range(floors):
                y = story * floor_height
                instances[f"floor-{idx}"] = translated(ox, y, oz, "floor")
                instances[f"wall-n-{idx}"] = translated(ox, y, oz, "wall_x")
                instances[f"wall-s-{idx}"] = translated(ox, y, oz + depth - wall_thickness, "wall_x")
                instances[f"wall-w-{idx}"] = translated(ox, y, oz, "wall_z")
                instances[f"wall-e-{idx}"] = translated(ox + width - wall_thickness, y, oz, "wall_z")
                instances[f"col-nw-{idx}"] = translated(ox, y, oz, "column")
                instances[f"col-ne-{idx}"] = translated(ox + width - 0.5, y, oz, "column")
                instances[f"col-sw-{idx}"] = translated(ox, y, oz + depth - 0.5, "column")
                instances[f"col-se-{idx}"] = translated(ox + width - 0.5, y, oz + depth - 0.5, "column")
                wx = ox + 1.0
                while wx + 1.0 < ox + width - 1.0:
                    instances[f"win-n-{idx}-{wx:.0f}"] = translated(wx, y + 1.0, oz, "window")
                    instances[f"win-s-{idx}-{wx:.0f}"] = translated(
                        wx, y + 1.0, oz + depth - wall_thickness, "window"
                    )
                    wx += window_stride
                idx += 1
            roof_y = floors * floor_height
            instances[f"roof-{bx}-{bz}"] = translated(ox - 0.2, roof_y, oz - 0.2, "roof")
    return {"name": name, "meshes": meshes, "instances": instances}


def fixture_medium_campus():
    """Medium: ~10k–30k target blocks via multi-building campus."""
    return generate_building_campus(
        "M_medium",
        buildings_x=3,
        buildings_z=3,
        floors=6,
        width=10.0,
        depth=10.0,
        floor_height=3.0,
    )


def fixture_large_campus():
    """Large: optional 50k–100k class campus (`SU2MC_SCENE_LARGE=1`)."""
    return generate_building_campus(
        "L_large",
        buildings_x=5,
        buildings_z=5,
        floors=8,
        width=12.0,
        depth=12.0,
        floor_height=3.2,
    )


def fixture_high_triangle_shared(instances=64, grid=8):
    """Many instances sharing one high-triangle mesh (for material-map reuse measurement)."""
    # Subdivide a plane into grid*grid quads → 2 triangles each.
    vertices = []
    triangles = []
    colors = []
    for z in range(grid + 1):
        for x in range(grid + 1):
            vertices.append([x / grid, 0.0, z / grid])
    for z in range(grid):
        for x in range(grid):
            i0 = z * (grid + 1) + x
            i1 = i0 + 1
            i2 = i0 + (grid + 1)
            i3 = i2 + 1
            triangles.append([i0, i1, i3])
            triangles.append([i0, i3, i2])
            shade = int(40 + 180 * ((x + z) % 3) / 2)
            colors.append([shade, shade, 200])
            colors.append([shade, shade, 200])
    meshes = {"panel": {"vertices": vertices, "triangles": triangles, "colors": colors}}
    placed = {}
    cols = int(instances ** 0.5) + 1
    for i in range(instances):
        placed[f"p-{i}"] = translated((i % cols) * 1.5, 0, (i // cols) * 1.5, "panel")
    return {"name": "H_shared_panel", "meshes": meshes, "instances": placed}


def estimate_scene_memory_bytes(engine):
    """Rough deep sizeof for scene-related structures (decision metric, not exact RSS)."""
    import sys
    from collections import deque as _deque

    seen = set()

    def walk(obj):
        oid = id(obj)
        if oid in seen:
            return 0
        seen.add(oid)
        size = sys.getsizeof(obj)
        if isinstance(obj, dict):
            size += sum(walk(k) + walk(v) for k, v in obj.items())
        elif isinstance(obj, (list, tuple, set, frozenset, _deque)):
            size += sum(walk(item) for item in obj)
        return size

    return {
        "desired_bytes": walk(engine.desired),
        "contributions_bytes": walk(engine.contributions),
        "mesh_hash_bytes": walk(engine.mesh_geometry_hashes),
        "material_cache_bytes": walk(engine._material_match_cache),
        "meshes_bytes": walk(engine.meshes),
        "instances_bytes": walk(engine.instances),
    }


def scene_payload(session, request_id, revision, fixture, **overrides):
    data = {
        "session_id": session,
        "request_id": str(request_id),
        "base_revision": revision,
        "replace": True,
        "meshes": fixture["meshes"],
        "instances": fixture["instances"],
        "deleted": [],
        "scale": 1,
        "origin": [0, 0, 0],
        "block": "minecraft:white_concrete",
        "mode": "single",
    }
    data.update(overrides)
    return data


def triangle_count(meshes):
    return sum(len(mesh.get("triangles", [])) for mesh in meshes.values())


def full_scene_oracle_maps(session, fixture, *, build_min_y=-64, build_max_y=319, **scene_kwargs):
    """Fresh in-memory Engine rebuild (no state_path / no shared WAL).

    Returns Desired, SceneTarget, Units, Revoked, Contributions for E30-C checks.
    """
    from su2mc_core.engine import Engine

    engine = Engine()
    engine.bind({
        "session_id": session,
        "world_id": "w",
        "dimension": "minecraft:overworld",
        "anchor": [0, 80, 0],
        "build_min_y": build_min_y,
        "build_max_y": build_max_y,
        "owned": [],
    })
    payload = scene_payload(session, "oracle", 0, fixture, replace=True, **scene_kwargs)
    engine.scene(payload)
    return {
        "desired": dict(engine.desired),
        "scene_target": dict(engine.scene_target),
        "scene_target_units": dict(engine.scene_target_units),
        "desired_units": dict(engine.desired_units),
        "revoked": set(engine.revoked),
        "contributions": dict(engine.contributions),
    }


def full_scene_oracle(session, fixture, **scene_kwargs):
    """Back-compat: Desired map only (legacy scene performance callers)."""
    return full_scene_oracle_maps(session, fixture, **scene_kwargs)["desired"]
