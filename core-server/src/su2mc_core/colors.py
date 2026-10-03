"""sRGB / D65 -> CIELAB; deterministic nearest Euclidean distance (Delta E 76)."""
from functools import lru_cache
from math import sqrt
from .palette import PALETTE, CATALOG, CATEGORY_BLOCKS, CATEGORY_LABELS

FAMILIES = tuple(CATEGORY_LABELS)
DEFAULT_PALETTE = ('stable',)


@lru_cache(maxsize=128)
def candidates(families):
    if not families or any(family not in FAMILIES for family in families):
        raise ValueError('Unknown or empty color palette')
    blocks = tuple(sorted({block for family in families for block in CATEGORY_BLOCKS[family]}))
    if not blocks:
        raise ValueError('Color palette has no visible candidates')
    return blocks


def rgb(value):
    if not isinstance(value, (list, tuple)) or len(value) != 3 or any(type(v) is not int or not 0 <= v <= 255 for v in value):
        raise ValueError('RGB must contain three integers between 0 and 255')
    return tuple(value)


@lru_cache(maxsize=4096)
def to_lab(value):
    channels = [v / 255 for v in rgb(value)]
    r, g, b = [v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4 for v in channels]
    x = (0.4124564*r + 0.3575761*g + 0.1804375*b) / 0.95047
    y = 0.2126729*r + 0.7151522*g + 0.0721750*b
    z = (0.0193339*r + 0.1191920*g + 0.9503041*b) / 1.08883
    epsilon = (6/29) ** 3
    f = lambda t: t ** (1/3) if t > epsilon else t / (3*(6/29)**2) + 4/29
    fx, fy, fz = f(x), f(y), f(z)
    return (116*fy-16, 500*(fx-fy), 200*(fy-fz))


@lru_cache(maxsize=4096)
def nearest(value, families=DEFAULT_PALETTE):
    lab = to_lab(value)
    distance = lambda block: sum((a-b)**2 for a,b in zip(lab, to_lab(PALETTE[block])))
    # Equal-color alternatives (e.g. stone / infested stone / stairs) should
    # favor an ordinary complete block without sacrificing color distance.
    block = min(candidates(families), key=lambda candidate: (distance(candidate),
        'stable' not in CATALOG[candidate]['categories'], not CATALOG[candidate]['full_cube'],
        CATALOG[candidate]['source'] != 'model_textures', candidate))
    return block, sqrt(distance(block))
