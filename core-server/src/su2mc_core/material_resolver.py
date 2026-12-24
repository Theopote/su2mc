"""Cross-scene material-to-block color resolution and LRU cache helpers."""

from .colors import color_or_block, nearest, rgba
from .palette import BLOCK_ALLOWLIST, CATALOG, PALETTE, PALETTE_VERSION


def remember_material_match(cache, key, entry, limit):
    cache[key] = entry
    cache.move_to_end(key)
    while len(cache) > limit:
        cache.popitem(last=False)


def material_cache_get(cache, key):
    hit = cache.get(key)
    if hit is not None:
        cache.move_to_end(key)
    return hit


def resolve_material_color(
    color,
    families,
    exclude,
    mode,
    block,
    matches,
    *,
    cache,
    cache_limit,
    metrics,
    cache_snapshot=None,
    new_cache_entries=None,
    cache_stats=None,
):
    """Map one triangle/instance color; uses cross-scene material LRU cache."""
    if color is None:
        return block
    if isinstance(color, str):
        mapped = color_or_block(color, BLOCK_ALLOWLIST)
        cache_key = ("id", mapped, families, exclude, mode, block, PALETTE_VERSION)
        if cache_snapshot is not None:
            hit = cache_snapshot.get(cache_key)
            if hit is None:
                hit = {
                    "rgb": list(PALETTE.get(mapped, (0, 0, 0))),
                    "block": mapped,
                    "delta_e": 0.0,
                    "source": "material_id",
                }
                cache_snapshot[cache_key] = hit
                if new_cache_entries is not None:
                    new_cache_entries[cache_key] = hit
                if cache_stats is not None:
                    cache_stats[1] += 1
            elif cache_stats is not None:
                cache_stats[0] += 1
        else:
            hit = material_cache_get(cache, cache_key)
            if hit is None:
                hit = {
                    "rgb": list(PALETTE.get(mapped, (0, 0, 0))),
                    "block": mapped,
                    "delta_e": 0.0,
                    "source": "material_id",
                }
                remember_material_match(cache, cache_key, hit, cache_limit)
                metrics["material_cache_misses"] = int(metrics.get("material_cache_misses", 0)) + 1
            else:
                metrics["material_cache_hits"] = int(metrics.get("material_cache_hits", 0)) + 1
        matches[mapped] = hit
        return mapped
    source, alpha = rgba(color)
    cache_key = ("rgba" if alpha is not None else "rgb", source, alpha, families, exclude, mode, block, PALETTE_VERSION)
    if cache_snapshot is not None:
        hit = cache_snapshot.get(cache_key)
        if hit is None:
            mapped, distance = nearest(source, families, exclude, alpha=alpha)
            hit = {
                "rgb": list(source),
                "block": mapped,
                "delta_e": round(distance, 3),
                "source": CATALOG[mapped]["source"],
            }
            cache_snapshot[cache_key] = hit
            if new_cache_entries is not None:
                new_cache_entries[cache_key] = hit
            if cache_stats is not None:
                cache_stats[1] += 1
        elif cache_stats is not None:
            cache_stats[0] += 1
    else:
        hit = material_cache_get(cache, cache_key)
        if hit is None:
            mapped, distance = nearest(source, families, exclude, alpha=alpha)
            hit = {
                "rgb": list(source),
                "block": mapped,
                "delta_e": round(distance, 3),
                "source": CATALOG[mapped]["source"],
            }
            remember_material_match(cache, cache_key, hit, cache_limit)
            metrics["material_cache_misses"] = int(metrics.get("material_cache_misses", 0)) + 1
        else:
            metrics["material_cache_hits"] = int(metrics.get("material_cache_hits", 0)) + 1
    matches[(source, alpha)] = hit
    return hit["block"]
