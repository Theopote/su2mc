# Phase 2.1 communication capacity baseline

Measured compact JSON sizes (no request wrapper). Soft MC threshold uses 6 MiB before segmented `/v1/payload` upload; Core `MAX_BODY` remains 8 MiB per HTTP request.

| N | owned bytes | undo positions bytes | owned > 8 MiB | undo > 8 MiB |
|---|---:|---:|:---:|:---:|
| 10,000 | 548,891 | 118,891 | false | false |
| 50,000 | 2,788,891 | 638,891 | false | false |
| 100,000 | 5,588,891 | 1,288,891 | false | false |
| 160,000 | 9,008,891 | 2,128,891 | true | false |
| 200,000 | 11,288,891 | 2,688,891 | true | false |
| 700,000 | — | 9,688,891 | — | true |

`MAX_BODY` = 8,388,608 bytes. Owned entries use `{"pos":[i,80,0],"block":"minecraft:white_concrete"}`; undo uses `[i,80,0]` coordinate triples.
