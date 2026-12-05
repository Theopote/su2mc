"""Programmatic scene fixtures A–D for Phase 2.2.4a scene baselines."""

from su2mc_core.engine import IDENTITY


def box_mesh(size=1.0, color=None):
    s = float(size)
    colors = [color] * 12 if color is not None else None
    mesh = {
        "vertices": [
            [0, 0, 0], [s, 0, 0], [s, s, 0], [0, s, 0],
            [0, 0, s], [s, 0, s], [s, s, s], [0, s, s],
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


def translated(x=0.0, y=0.0, z=0.0, mesh_id="mesh"):
    matrix = list(IDENTITY)
    matrix[3] = float(x)
    matrix[7] = float(y)
    matrix[11] = float(z)
    return {"mesh_id": mesh_id, "transform": matrix}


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
