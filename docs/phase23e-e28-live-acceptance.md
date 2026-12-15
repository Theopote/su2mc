# SU2MC — E28 Live Acceptance Record

**Status:** NOT RUN (template ready)  
**Core / plugin / mod baseline:** 0.10.58 (fill Git SHA after release tag)  
**Freeze held:** G64 / Prefetch 2 / Max Tickets 3 / 2 ms; WAL / Ownership / Undo Stamp / player-protect / non-destructive build.  
**Rule:** Unrun items must stay **NOT RUN**. Never mark PASS without live evidence.

## Environment

| Component | Version / identity | Notes |
|-----------|-------------------|-------|
| Git SHA | _(fill)_ | |
| Core | 0.10.58 | |
| SketchUp plugin | 0.10.58 | SketchUp version: _(fill)_ |
| Minecraft mod | 0.10.58 | MC / loader: _(fill)_ |
| Test model | _(fill path / name)_ | Prefer a simple cube first |
| Minecraft save | _(fill)_ | |

## A. Basic sync

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| Start Core; connect SketchUp + Minecraft | All three linked | | NOT RUN | |
| Sync a simple cube | Blocks appear once | | NOT RUN | |
| Sync multiple independent groups | Each group builds | | NOT RUN | |
| Sync selection only | Only selection builds | | NOT RUN | |
| Resync same model | No duplicate construction | | NOT RUN | |

## B. Incremental updates

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| Move component | World updates in place | | NOT RUN | |
| Rotate component | Orientation matches | | NOT RUN | |
| Non-uniform scale | Scale applies | | NOT RUN | |
| Change material | Palette updates | | NOT RUN | |
| Add component | New blocks appear | | NOT RUN | |
| Delete component | Non-destructive retention where required | | NOT RUN | |
| Edit nested component | Nested delta applies | | NOT RUN | |

## C. Lifecycle

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| Auto-sync continuous edits | Pending drained | | NOT RUN | |
| Pause then resume auto-sync | Resume without loss | | NOT RUN | |
| Cancel during compute | Clean cancel; retry OK | | NOT RUN | |
| Switch SketchUp doc A → B → A | Session / scene correct | | NOT RUN | |
| Restart Core then resync | Rebind + sync OK | | NOT RUN | |
| Exit MC save and re-enter | Construction continues | | NOT RUN | |

## Fault recovery (before release candidate)

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| Segmented undo COMMIT retry | Same request_id / COMMIT | | NOT RUN | |
| Core crash mid undo recovery | Gate + ready_before survive | | NOT RUN | |
| Consecutive checkpoint failures | First ready_before kept (R01) | | NOT RUN | |
| Rebind durable checkpoint fail | Recovery Required; no undo grant (R02) | | NOT RUN | |
| Real SketchUp linkage | End-to-end OK | | NOT RUN | |
| Minecraft process crash | Recover / rebind OK | | NOT RUN | |

## Summary

| Gate | Result |
|------|--------|
| E28 A–C basic live | NOT RUN |
| Fault recovery special | NOT RUN |
| Release candidate | Blocked until live PASS |

## Exceptions observed

_(none yet)_
