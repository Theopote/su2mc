"""sRGB / D65 -> CIELAB; deterministic nearest perceptual distance (CIEDE2000)."""
from functools import lru_cache
from math import atan2, cos, degrees, exp, hypot, radians, sin, sqrt
from .palette import PALETTE, CATALOG, CATEGORY_BLOCKS, CATEGORY_LABELS, BLOCK_ALLOWLIST

FAMILIES = tuple(CATEGORY_LABELS)
DEFAULT_PALETTE = ('stable',)
EXCLUDE_FLAGS = ('falling', 'fluid')
# SketchUp material alpha < 0.85 (217/255) prefers transparent glass blocks when available.
TRANSLUCENT_ALPHA_THRESHOLD = 217
TRANSPARENT_GLASS_BLOCKS = frozenset(
    block for block in CATEGORY_BLOCKS['glass']
    if 'glass' in block or block == 'minecraft:ice'
)


def normalize_exclude(exclude):
    if exclude is None:
        return ()
    if not isinstance(exclude, (list, tuple)):
        raise ValueError('exclude must be a list of falling/fluid')
    flags = tuple(sorted(set(exclude)))
    if any(flag not in EXCLUDE_FLAGS for flag in flags):
        raise ValueError('exclude only allows falling and fluid')
    return flags


@lru_cache(maxsize=256)
def candidates(families, exclude=()):
    if not families or any(family not in FAMILIES for family in families):
        raise ValueError('Unknown or empty color palette')
    exclude = normalize_exclude(exclude)
    blocks = {
        block for family in families for block in CATEGORY_BLOCKS[family]
        if block in BLOCK_ALLOWLIST
    }
    for flag in exclude:
        blocks = {block for block in blocks if not CATALOG[block][flag]}
    blocks = tuple(sorted(blocks))
    if not blocks:
        raise ValueError('Color palette has no visible candidates')
    return blocks


def rgb(value):
    if not isinstance(value, (list, tuple)) or len(value) != 3 or any(type(v) is not int or not 0 <= v <= 255 for v in value):
        raise ValueError('RGB must contain three integers between 0 and 255')
    return tuple(value)


def rgba(value):
    """Accept [r, g, b] (alpha=None) or [r, g, b, a] with 0..255 integers."""
    if not isinstance(value, (list, tuple)) or len(value) not in (3, 4) or any(type(v) is not int or not 0 <= v <= 255 for v in value):
        raise ValueError('RGB(A) must contain three or four integers between 0 and 255')
    if len(value) == 4:
        return (value[0], value[1], value[2]), value[3]
    return (value[0], value[1], value[2]), None


def color_or_block(value, blocks):
    """Accept null-checked RGB(A) or an exact registered block id string."""
    if isinstance(value, str):
        if value not in blocks:
            raise ValueError('Unknown block id in colors')
        return value
    return rgba(value)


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


def delta_e_2000(lab1, lab2):
    """Standard CIEDE2000 perceptual color difference (Sharma, Wu, Dalal 2005)."""
    L1, a1, b1 = lab1
    L2, a2, b2 = lab2
    if L1 == L2 and a1 == a2 and b1 == b2:
        return 0.0
    C1 = hypot(a1, b1)
    C2 = hypot(a2, b2)
    C_bar = 0.5 * (C1 + C2)
    C_bar7 = C_bar ** 7
    G = 0.5 * (1.0 - sqrt(C_bar7 / (C_bar7 + 6103515625.0)))  # 25**7 = 6103515625
    a1p = (1.0 + G) * a1
    a2p = (1.0 + G) * a2
    C1p = hypot(a1p, b1)
    C2p = hypot(a2p, b2)
    h1p = 0.0 if (b1 == 0.0 and a1p == 0.0) else (degrees(atan2(b1, a1p)) % 360.0)
    h2p = 0.0 if (b2 == 0.0 and a2p == 0.0) else (degrees(atan2(b2, a2p)) % 360.0)

    dLp = L2 - L1
    dCp = C2p - C1p
    C_prod = C1p * C2p
    if C_prod == 0.0:
        dhp = 0.0
    else:
        dh = h2p - h1p
        if dh > 180.0:
            dhp = dh - 360.0
        elif dh < -180.0:
            dhp = dh + 360.0
        else:
            dhp = dh
    dHp = 2.0 * sqrt(C_prod) * sin(radians(dhp * 0.5))

    L_barp = 0.5 * (L1 + L2)
    C_barp = 0.5 * (C1p + C2p)
    if C_prod == 0.0:
        h_barp = h1p + h2p
    elif abs(h1p - h2p) <= 180.0:
        h_barp = 0.5 * (h1p + h2p)
    elif (h1p + h2p) < 360.0:
        h_barp = 0.5 * (h1p + h2p + 360.0)
    else:
        h_barp = 0.5 * (h1p + h2p - 360.0)

    T = (
        1.0
        - 0.17 * cos(radians(h_barp - 30.0))
        + 0.24 * cos(radians(2.0 * h_barp))
        + 0.32 * cos(radians(3.0 * h_barp + 6.0))
        - 0.20 * cos(radians(4.0 * h_barp - 63.0))
    )
    d_theta = 30.0 * exp(-(((h_barp - 275.0) / 25.0) ** 2))
    C_barp7 = C_barp ** 7
    RC = 2.0 * sqrt(C_barp7 / (C_barp7 + 6103515625.0))
    L_diff_sq = (L_barp - 50.0) ** 2
    SL = 1.0 + (0.015 * L_diff_sq) / sqrt(20.0 + L_diff_sq)
    SC = 1.0 + 0.045 * C_barp
    SH = 1.0 + 0.015 * C_barp * T
    RT = -sin(radians(2.0 * d_theta)) * RC

    tL = dLp / SL
    tC = dCp / SC
    tH = dHp / SH
    return sqrt(max(0.0, tL * tL + tC * tC + tH * tH + RT * tC * tH))


@lru_cache(maxsize=4096)
def nearest(value, families=DEFAULT_PALETTE, exclude=(), alpha=None):
    source_rgb, parsed_alpha = rgba(value)
    if alpha is None:
        alpha = parsed_alpha
    lab = to_lab(source_rgb)
    pool = candidates(families, exclude)
    if alpha is not None:
        if alpha < TRANSLUCENT_ALPHA_THRESHOLD:
            glass_pool = tuple(b for b in pool if b in TRANSPARENT_GLASS_BLOCKS)
            if glass_pool:
                pool = glass_pool
        else:
            opaque_pool = tuple(b for b in pool if b not in TRANSPARENT_GLASS_BLOCKS)
            if opaque_pool:
                pool = opaque_pool
    # Equal-color alternatives (e.g. stone / infested stone / stairs) should
    # favor an ordinary complete block without sacrificing color distance.
    best_block = None
    best_dist = None
    best_key = None
    for candidate in pool:
        d = delta_e_2000(lab, to_lab(PALETTE[candidate]))
        key = (
            d,
            'stable' not in CATALOG[candidate]['categories'],
            not CATALOG[candidate]['full_cube'],
            CATALOG[candidate]['source'] != 'model_textures',
            candidate,
        )
        if best_key is None or key < best_key:
            best_key = key
            best_block = candidate
            best_dist = d
    return best_block, best_dist
