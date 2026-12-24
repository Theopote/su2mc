# Phase 2.2.4b medium campus scene performance baseline

Measured through real `Engine.scene()` after mesh geometry-hash + material-match caches.

Observations on this machine:

- Medium campus first generate ≈10.5k targets / 927 instances; voxelize dominates (~717 ms).
- Noop: `recomputed=0`, `cached=927`, `hash_miss=0`, `voxelize_ms=0`.
- Move one instance: `recomputed=1` only; wall ≈62 ms vs first ≈796 ms.

| fixture | op | wall_ms | scene_ms | validate | diff | hash | voxelize | material | merge | requeue | storage | recomputed | cached | hash_miss | mat_hit | mat_miss | probes | targets |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| M_medium | first_generate | 795.654 | 727.502 | 0.098 | 0.484 | 0.273 | 717.025 | 0.0 | 1.8 | 5.105 | 66.171 | 927 | 0 | 6 | 0 | 0 | 83808 | 10584 |
| M_medium | noop_repeat | 58.889 | 7.26 | 0.117 | 0.194 | 0.058 | 0.0 | 0.0 | 1.161 | 4.509 | 50.293 | 0 | 927 | 0 | 0 | 0 | 0 | 10584 |
| M_medium | move_instance | 62.358 | 11.686 | 0.032 | 0.244 | 0.005 | 4.056 | 0.0 | 1.224 | 4.877 | 49.464 | 1 | 926 | 0 | 0 | 0 | 480 | 10594 |

Small A–D matrix: `docs/phase224-scene-baseline.md`. ACK 10k/100k defaults unchanged (`SU2MC_PERF_LARGE=1` for 500k).

Default unittest writes `.su2mc/*-baseline-latest.json` only. Set `SU2MC_SCENE_WRITE_DOCS=1` to refresh docs. `SU2MC_SCENE_LARGE=1` adds the large campus.
