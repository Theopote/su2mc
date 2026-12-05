# Phase 2.2.4c cache safety & large scene evaluation

Geometry hashes commit only after successful `scene()`. Material cache is bounded LRU. Dirty Chunk is **not** implemented this round.

## Medium

- Move wall=100.936 ms, scene_ms=18.746, merge+requeue=9.525 ms (9.4% of wall), storage=80.119 ms (79.4% of wall).
| fixture | op | wall_ms | scene_ms | voxelize | merge | requeue | storage | recomputed | cached | hash_hit | hash_compute | hash_changed | mat_hit | targets |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| M_medium | first_generate | 1203.252 | 1108.97 | 1094.839 | 2.212 | 7.188 | 91.688 | 927 | 0 | 0 | 6 | 6 | 0 | 10584 |
| M_medium | noop_repeat | 106.179 | 14.124 | 0.0 | 1.986 | 9.318 | 89.893 | 0 | 927 | 6 | 6 | 0 | 0 | 10584 |
| M_medium | move_instance | 100.936 | 18.746 | 6.336 | 1.818 | 7.707 | 80.119 | 1 | 926 | 12 | 0 | 0 | 0 | 10594 |
| M_medium | delete_instance | 124.055 | 16.012 | 0.0 | 2.279 | 10.777 | 105.879 | 0 | 926 | 12 | 0 | 0 | 0 | 10520 |
| M_medium | edit_shared_mesh | 525.341 | 436.468 | 415.957 | 2.375 | 14.494 | 86.567 | 53 | 873 | 11 | 1 | 1 | 0 | 11050 |
| M_medium | pure_material | 134.191 | 31.669 | 0.0 | 3.869 | 9.152 | 100.229 | 0 | 926 | 6 | 6 | 0 | 11111 | 11050 |
| M_medium | palette_change | 128.044 | 29.407 | 0.0 | 3.366 | 8.712 | 96.273 | 0 | 926 | 6 | 6 | 0 | 11111 | 11050 |
| M_medium | global_material | 102.47 | 14.247 | 0.0 | 2.499 | 8.682 | 85.783 | 0 | 926 | 6 | 6 | 0 | 0 | 11050 |

## Large

- Move wall=493.051 ms, scene_ms=99.624, merge+requeue=71.288 ms (14.5% of wall), storage=382.408 ms (77.6% of wall).
| fixture | op | wall_ms | scene_ms | voxelize | merge | requeue | storage | recomputed | cached | hash_hit | hash_compute | hash_changed | mat_hit | targets |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| L_large | first_generate | 6828.112 | 6450.271 | 6354.766 | 13.141 | 57.847 | 368.18 | 3825 | 0 | 0 | 6 | 6 | 0 | 59800 |
| L_large | noop_repeat | 489.606 | 89.651 | 0.0 | 14.292 | 59.057 | 382.618 | 0 | 3825 | 6 | 6 | 0 | 0 | 59800 |
| L_large | move_instance | 493.051 | 99.624 | 10.596 | 14.995 | 56.293 | 382.408 | 1 | 3824 | 12 | 0 | 0 | 0 | 59812 |
| L_large | delete_instance | 573.984 | 119.322 | 0.0 | 17.848 | 82.1 | 441.181 | 0 | 3824 | 12 | 0 | 0 | 0 | 59700 |
| L_large | edit_shared_mesh | 2988.842 | 2577.788 | 2455.212 | 15.905 | 85.013 | 397.456 | 199 | 3625 | 11 | 1 | 1 | 0 | 62388 |
| L_large | pure_material | 613.621 | 182.555 | 0.0 | 23.196 | 79.212 | 421.378 | 0 | 3824 | 6 | 6 | 0 | 45887 | 62388 |
| L_large | palette_change | 634.554 | 180.246 | 0.0 | 24.759 | 70.842 | 444.762 | 0 | 3824 | 6 | 6 | 0 | 45887 | 62388 |
| L_large | global_material | 525.143 | 103.056 | 0.0 | 17.419 | 68.847 | 412.097 | 0 | 3824 | 6 | 6 | 0 | 0 | 62388 |

## Approximate scene memory

- `desired_bytes`: 7,564,425 bytes
- `contributions_bytes`: 6,436,991 bytes
- `mesh_hash_bytes`: 1,181 bytes
- `material_cache_bytes`: 128 bytes
- `meshes_bytes`: 15,198 bytes
- `instances_bytes`: 1,644,154 bytes

## Dirty Chunk decision

Max (merge+requeue)/wall among move samples = 14.5%. Full contribution merge is not the dominant cost versus persistence; **Dirty Chunk is deferred**. Prefer Phase 2.3 Minecraft client performance next.

## Mesh-level triangle map reuse (T09)

- High-triangle shared panel: 200 tris × 36 instances.
- Color-level `material_map_ms`: first=10.408 / noop=8.962.
- Experimental Mesh→`triangle_blocks` build/reuse: 0.245 / 0.017 ms.
- **Decision: keep color-level LRU only**; do not ship Mesh-level mapping cache.

Set `SU2MC_SCENE_WRITE_DOCS=1` to refresh. `SU2MC_SCENE_LARGE=1` runs the large matrix.
