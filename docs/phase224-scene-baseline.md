# Phase 2.2.4a scene performance baseline

Measured through real `Engine.scene()` on fixtures A–D. Material ops record whether voxelization was skipped (`material_skipped_voxelize`); this phase observes current behavior only.

| fixture | op | wall_ms | scene_ms | validate | diff | hash | voxelize | material | merge | requeue | storage | recomputed | cached | meshes | instances | triangles | contrib | targets |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| A_single | first_generate | 31.524 | 0.731 | 0.038 | 0.001 | 0.019 | 0.632 | 0.0 | 0.003 | 0.019 | 30.688 | 1 | 0 | 1 | 1 | 12 | 8 | 8 |
| A_single | noop_repeat | 32.63 | 0.122 | 0.04 | 0.001 | 0.036 | 0.0 | 0.0 | 0.004 | 0.019 | 32.393 | 0 | 1 | 1 | 1 | 12 | 8 | 8 |
| A_single | move_instance | 31.347 | 0.773 | 0.023 | 0.001 | 0.039 | 0.661 | 0.0 | 0.004 | 0.021 | 30.485 | 1 | 0 | 1 | 1 | 12 | 8 | 8 |
| A_single | rotate_instance | 31.059 | 0.76 | 0.021 | 0.001 | 0.037 | 0.653 | 0.0 | 0.004 | 0.021 | 30.206 | 1 | 0 | 1 | 1 | 12 | 8 | 8 |
| A_single | add_instance | 33.097 | 1.04 | 0.025 | 0.003 | 0.046 | 0.89 | 0.0 | 0.008 | 0.041 | 31.955 | 1 | 1 | 1 | 2 | 12 | 16 | 16 |
| A_single | delete_instance | 31.373 | 0.117 | 0.024 | 0.001 | 0.041 | 0.0 | 0.0 | 0.004 | 0.021 | 31.162 | 0 | 1 | 1 | 1 | 12 | 8 | 8 |
| A_single | edit_shared_mesh | 32.483 | 1.093 | 0.041 | 0.001 | 0.037 | 0.957 | 0.0 | 0.005 | 0.025 | 31.287 | 1 | 0 | 1 | 1 | 12 | 12 | 12 |
| A_single | single_component_material | 39.455 | 1.452 | 0.086 | 0.002 | 0.043 | 0.677 | 0.585 | 0.006 | 0.025 | 37.879 | 1 | 0 | 1 | 1 | 12 | 8 | 8 |
| A_single | global_material | 30.288 | 0.389 | 0.087 | 0.002 | 0.037 | 0.0 | 0.216 | 0.005 | 0.02 | 29.781 | 0 | 1 | 1 | 1 | 12 | 8 | 8 |
| A_single | change_scale | 33.912 | 2.529 | 0.061 | 0.001 | 0.044 | 2.298 | 0.027 | 0.009 | 0.037 | 31.26 | 1 | 0 | 1 | 1 | 12 | 26 | 26 |
| A_single | restore_original | 32.327 | 0.764 | 0.041 | 0.001 | 0.037 | 0.641 | 0.0 | 0.004 | 0.021 | 31.454 | 1 | 0 | 1 | 1 | 12 | 8 | 8 |
| B_multilayer | first_generate | 48.283 | 15.425 | 0.111 | 0.003 | 0.039 | 15.072 | 0.0 | 0.038 | 0.096 | 32.736 | 4 | 0 | 1 | 4 | 12 | 260 | 124 |
| B_multilayer | noop_repeat | 33.561 | 0.29 | 0.043 | 0.003 | 0.037 | 0.0 | 0.0 | 0.045 | 0.121 | 33.149 | 0 | 4 | 1 | 4 | 12 | 260 | 124 |
| B_multilayer | move_instance | 38.209 | 3.458 | 0.023 | 0.005 | 0.038 | 3.205 | 0.0 | 0.038 | 0.104 | 34.645 | 1 | 3 | 1 | 4 | 12 | 260 | 144 |
| B_multilayer | rotate_instance | 37.673 | 3.488 | 0.022 | 0.005 | 0.036 | 3.215 | 0.0 | 0.04 | 0.118 | 34.081 | 1 | 3 | 1 | 4 | 12 | 260 | 164 |
| B_multilayer | add_instance | 37.164 | 3.512 | 0.022 | 0.006 | 0.037 | 3.184 | 0.0 | 0.051 | 0.145 | 33.548 | 1 | 4 | 1 | 5 | 12 | 316 | 220 |
| B_multilayer | delete_instance | 34.872 | 0.385 | 0.023 | 0.004 | 0.043 | 0.0 | 0.0 | 0.048 | 0.213 | 34.378 | 0 | 4 | 1 | 4 | 12 | 260 | 164 |
| B_multilayer | edit_shared_mesh | 66.7 | 18.512 | 0.039 | 0.007 | 0.037 | 18.169 | 0.0 | 0.046 | 0.147 | 48.067 | 4 | 0 | 1 | 4 | 12 | 314 | 202 |
| B_multilayer | single_component_material | 50.315 | 15.301 | 0.047 | 0.006 | 0.036 | 14.949 | 0.055 | 0.038 | 0.114 | 34.878 | 4 | 0 | 1 | 4 | 12 | 260 | 164 |
| B_multilayer | global_material | 32.971 | 0.415 | 0.061 | 0.004 | 0.042 | 0.0 | 0.061 | 0.053 | 0.143 | 32.431 | 0 | 4 | 1 | 4 | 12 | 260 | 164 |
| B_multilayer | change_scale | 62.695 | 26.194 | 0.049 | 0.005 | 0.036 | 25.694 | 0.056 | 0.063 | 0.218 | 36.372 | 4 | 0 | 1 | 4 | 12 | 440 | 312 |
| B_multilayer | restore_original | 52.7 | 15.552 | 0.037 | 0.006 | 0.034 | 15.286 | 0.0 | 0.032 | 0.101 | 37.018 | 4 | 0 | 1 | 4 | 12 | 260 | 124 |
| C_repeated | first_generate | 38.571 | 4.264 | 0.041 | 0.011 | 0.022 | 4.095 | 0.0 | 0.014 | 0.029 | 34.16 | 16 | 0 | 1 | 16 | 12 | 16 | 16 |
| C_repeated | noop_repeat | 31.066 | 0.151 | 0.038 | 0.008 | 0.037 | 0.0 | 0.0 | 0.013 | 0.023 | 30.769 | 0 | 16 | 1 | 16 | 12 | 16 | 16 |
| C_repeated | move_instance | 33.517 | 0.42 | 0.025 | 0.008 | 0.04 | 0.276 | 0.0 | 0.011 | 0.023 | 32.956 | 1 | 15 | 1 | 16 | 12 | 16 | 15 |
| C_repeated | rotate_instance | 33.538 | 0.417 | 0.023 | 0.008 | 0.041 | 0.275 | 0.0 | 0.012 | 0.024 | 32.989 | 1 | 15 | 1 | 16 | 12 | 16 | 16 |
| C_repeated | add_instance | 31.435 | 0.525 | 0.023 | 0.011 | 0.049 | 0.361 | 0.0 | 0.014 | 0.026 | 30.763 | 1 | 16 | 1 | 17 | 12 | 17 | 17 |
| C_repeated | delete_instance | 32.696 | 0.204 | 0.024 | 0.009 | 0.086 | 0.0 | 0.0 | 0.013 | 0.027 | 32.352 | 0 | 16 | 1 | 16 | 12 | 16 | 16 |
| C_repeated | edit_shared_mesh | 37.017 | 4.376 | 0.039 | 0.019 | 0.04 | 4.191 | 0.0 | 0.012 | 0.026 | 32.492 | 16 | 0 | 1 | 16 | 12 | 16 | 16 |
| C_repeated | single_component_material | 37.614 | 4.291 | 0.05 | 0.015 | 0.045 | 3.944 | 0.158 | 0.015 | 0.023 | 33.163 | 16 | 0 | 1 | 16 | 12 | 16 | 16 |
| C_repeated | global_material | 32.493 | 0.325 | 0.051 | 0.008 | 0.038 | 0.0 | 0.15 | 0.017 | 0.023 | 32.005 | 0 | 16 | 1 | 16 | 12 | 16 | 16 |
| C_repeated | change_scale | 38.23 | 7.182 | 0.063 | 0.014 | 0.047 | 6.807 | 0.146 | 0.019 | 0.036 | 30.872 | 16 | 0 | 1 | 16 | 12 | 37 | 37 |
| C_repeated | restore_original | 35.655 | 3.999 | 0.039 | 0.015 | 0.04 | 3.827 | 0.0 | 0.011 | 0.025 | 31.504 | 16 | 0 | 1 | 16 | 12 | 16 | 16 |
| D_cluster | first_generate | 54.811 | 18.618 | 0.088 | 0.005 | 0.089 | 18.117 | 0.0 | 0.041 | 0.199 | 36.037 | 6 | 0 | 3 | 6 | 36 | 306 | 306 |
| D_cluster | noop_repeat | 36.394 | 0.49 | 0.09 | 0.005 | 0.093 | 0.0 | 0.0 | 0.05 | 0.189 | 35.752 | 0 | 6 | 3 | 6 | 36 | 306 | 306 |
| D_cluster | move_instance | 37.845 | 2.097 | 0.022 | 0.006 | 0.1 | 1.663 | 0.0 | 0.046 | 0.19 | 35.644 | 1 | 5 | 3 | 6 | 36 | 306 | 306 |
| D_cluster | rotate_instance | 39.802 | 2.013 | 0.023 | 0.006 | 0.102 | 1.571 | 0.0 | 0.049 | 0.194 | 37.678 | 1 | 5 | 3 | 6 | 36 | 306 | 306 |
| D_cluster | add_instance | 38.377 | 2.351 | 0.026 | 0.008 | 0.122 | 1.817 | 0.0 | 0.057 | 0.241 | 35.895 | 1 | 6 | 3 | 7 | 36 | 332 | 332 |
| D_cluster | delete_instance | 41.528 | 0.463 | 0.023 | 0.005 | 0.111 | 0.0 | 0.0 | 0.054 | 0.2 | 40.956 | 0 | 6 | 3 | 6 | 36 | 306 | 306 |
| D_cluster | edit_shared_mesh | 41.018 | 5.001 | 0.058 | 0.007 | 0.121 | 4.463 | 0.0 | 0.048 | 0.229 | 35.887 | 2 | 4 | 3 | 6 | 36 | 322 | 322 |
| D_cluster | single_component_material | 41.888 | 4.131 | 0.09 | 0.008 | 0.129 | 3.264 | 0.308 | 0.06 | 0.194 | 37.6 | 2 | 4 | 3 | 6 | 36 | 306 | 306 |
| D_cluster | global_material | 35.752 | 0.851 | 0.09 | 0.005 | 0.095 | 0.0 | 0.358 | 0.053 | 0.183 | 34.75 | 0 | 6 | 3 | 6 | 36 | 306 | 306 |
| D_cluster | change_scale | 67.683 | 30.447 | 0.087 | 0.009 | 0.157 | 29.638 | 0.086 | 0.077 | 0.282 | 37.06 | 6 | 0 | 3 | 6 | 36 | 442 | 420 |
| D_cluster | restore_original | 57.421 | 19.829 | 0.135 | 0.008 | 0.183 | 19.161 | 0.0 | 0.047 | 0.203 | 37.404 | 6 | 0 | 3 | 6 | 36 | 306 | 306 |

## Material voxelize observation

- `A_single` / `single_component_material`: recomputed=1, skipped_voxelize=False
- `A_single` / `global_material`: recomputed=0, skipped_voxelize=True
- `B_multilayer` / `single_component_material`: recomputed=4, skipped_voxelize=False
- `B_multilayer` / `global_material`: recomputed=0, skipped_voxelize=True
- `C_repeated` / `single_component_material`: recomputed=16, skipped_voxelize=False
- `C_repeated` / `global_material`: recomputed=0, skipped_voxelize=True
- `D_cluster` / `single_component_material`: recomputed=2, skipped_voxelize=False
- `D_cluster` / `global_material`: recomputed=0, skipped_voxelize=True

Default unittest writes `.su2mc/scene-baseline-latest.json` only. Set `SU2MC_SCENE_WRITE_DOCS=1` to refresh this document.
