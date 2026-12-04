# Phase 2.1 communication capacity baseline

Measured compact JSON sizes (no request wrapper).

## Limits

| Limit | Bytes | Role |
|---|---:|---|
| Soft (MC) | 6 MiB | Switch from direct `/v1/bind` or `/v1/undo` to segmented `/v1/payload` |
| HTTP `MAX_BODY` | 8 MiB | Hard cap per single HTTP request |
| Assemble `MAX_PAYLOAD_BYTES` | 64 MiB | Full staged payload cap (client preflight + Core reject) |

## Compact JSON sizes

Owned entries use `{"pos":[i,80,0],"block":"minecraft:white_concrete"}`; undo uses `[i,80,0]` coordinate triples.

| N | owned bytes | undo positions bytes | owned > 8 MiB | undo > 8 MiB |
|---|---:|---:|:---:|:---:|
| 10,000 | 548,891 | 118,891 | false | false |
| 50,000 | 2,788,891 | 638,891 | false | false |
| 100,000 | 5,588,891 | 1,288,891 | false | false |
| 160,000 | 9,008,891 | 2,128,891 | true | false |
| 200,000 | 11,288,891 | 2,688,891 | true | false |
| 700,000 | — | 9,688,891 | — | true |

`MAX_BODY` = 8,388,608 bytes.
