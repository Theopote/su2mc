"""Generate a complete vanilla block catalog from local registry facts and assets.

Build-time Pillow only; shipped output contains RGB/metadata, never texture PNGs.
Run mc-mod/gradlew.bat exportBlockCatalog before this script.
"""
import argparse
from functools import lru_cache
import io
import json
from pathlib import Path
import zipfile
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
INVISIBLE = {'air', 'cave_air', 'void_air', 'barrier', 'structure_void', 'light', 'moving_piston'}
CATEGORY_LABELS = {
    'all':'全部安全建筑方块', 'full_cube':'完整安全建筑方块',
    'stable':'稳定完整建筑方块', 'concrete':'混凝土', 'wool':'羊毛', 'glazed_terracotta':'带釉陶瓦',
    'stone':'石材与矿石', 'wood':'木材与木制品', 'earth':'泥土、沙与自然地表',
    'terracotta':'陶瓦', 'glass':'玻璃与透明材质', 'metal':'金属、宝石与储存方块',
    'plants':'植物、树叶与农作物', 'lighting':'发光方块', 'functional':'功能、红石与特殊方块',
    'partial':'非完整形状', 'fluids':'液体与默认含水方块',
}


def categories(name, facts):
    tags = {'all'}
    if facts['full_cube']: tags.add('full_cube')
    if facts['full_cube'] and not facts['fluid'] and not facts['falling'] and not facts['random_ticks'] and not any(w in name for w in ('tnt', 'command_block', 'spawner', 'infested', 'sculk', 'magma', 'fire', 'portal')):
        tags.add('stable')
    if not facts['full_cube']: tags.add('partial')
    if facts['fluid']: tags.add('fluids')
    if facts['light']: tags.add('lighting')
    for kind in ('concrete', 'wool', 'glazed_terracotta'):
        if name.endswith('_'+kind): tags.add(kind)
    if 'terracotta' in name: tags.add('terracotta')
    if any(w in name for w in ('glass', 'ice')): tags.add('glass')
    if any(w in name for w in ('stone', 'granite', 'diorite', 'andesite', 'tuff', 'calcite', 'basalt', 'obsidian', 'ore', 'deepslate', 'prismarine', 'quartz', 'brick')): tags.add('stone')
    if any(w in name for w in ('dirt', 'sand', 'gravel', 'mud', 'clay', 'podzol', 'mycelium', 'grass_block', 'snow', 'moss')): tags.add('earth')
    if any(w in name for w in ('copper', 'iron', 'gold', 'diamond', 'emerald', 'lapis', 'netherite', 'amethyst', 'coal_block', 'redstone_block')): tags.add('metal')
    if any(w in name for w in ('oak', 'birch', 'spruce', 'jungle', 'acacia', 'mangrove', 'cherry', 'bamboo', 'crimson', 'warped', 'planks', 'log', 'wood', 'stem')): tags.add('wood')
    if any(w in facts['class'] for w in ('Plant', 'Flower', 'Bush', 'Crop', 'Leaves', 'Sapling', 'Vine', 'Roots', 'Mushroom', 'Cactus', 'SugarCane', 'TallGrass', 'Seagrass', 'Kelp', 'Growing', 'Bamboo', 'Waterlily', 'Coral')) or any(w in name for w in ('leaves', 'grass', 'flower', 'fern', 'sapling', 'lichen', 'petals')): tags.add('plants')
    if len(tags - {'all', 'full_cube', 'stable', 'partial', 'lighting', 'fluids'}) == 0: tags.add('functional')
    return sorted(tags)


def condition_matches(condition, properties):
    if not condition: return True
    if 'OR' in condition: return any(condition_matches(c, properties) for c in condition['OR'])
    if 'AND' in condition: return all(condition_matches(c, properties) for c in condition['AND'])
    return all(properties.get(k) in str(v).split('|') for k,v in condition.items())


def default_models(states, properties):
    variants = states.get('variants', {})
    for key, value in variants.items():
        conditions = dict(part.split('=', 1) for part in key.split(',') if part)
        if condition_matches(conditions, properties):
            yield (value[0] if isinstance(value, list) else value)['model']
            break
    for part in states.get('multipart', []):
        if condition_matches(part.get('when'), properties):
            value = part['apply']
            yield (value[0] if isinstance(value, list) else value)['model']


def asset_path(resource, kind):
    namespace, path = resource.split(':', 1) if ':' in resource else ('minecraft', resource)
    return f'assets/{namespace}/{kind}/{path}'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('client_jar', type=Path)
    parser.add_argument('--registry', type=Path, default=ROOT/'.su2mc/block-registry.json')
    parser.add_argument('--palette-version', default='vanilla-1.21.10-full-catalog-v1')
    args = parser.parse_args()
    registry = json.loads(args.registry.read_text(encoding='utf-8'))
    catalog = {}
    with zipfile.ZipFile(args.client_jar) as archive:
        assets = set(archive.namelist())
        supported_blocks = {
            'minecraft:' + Path(name).stem
            for name in assets
            if name.startswith('assets/minecraft/blockstates/') and name.endswith('.json')
        }
        missing_blocks = set(registry)-supported_blocks
        if missing_blocks:
            print(f'Ignoring {len(missing_blocks)} registry blocks absent from client assets')
        reference_grass = Image.open(io.BytesIO(archive.read('assets/minecraft/textures/colormap/grass.png'))).convert('RGB').getpixel((127,191))
        @lru_cache(None)
        def model(resource):
            if resource.startswith('builtin/'): return {}
            path = asset_path(resource, 'models') + '.json'
            if path not in assets: return {}
            data = json.loads(archive.read(path))
            parent = model(data['parent']) if data.get('parent') else {}
            return {**parent, **data, 'textures':{**parent.get('textures', {}), **data.get('textures', {})}}

        @lru_cache(None)
        def texture_color(resource, tint):
            path = asset_path(resource, 'textures') + '.png'
            if path not in assets: return None
            image = Image.open(io.BytesIO(archive.read(path))).convert('RGBA')
            pixels = list(image.get_flattened_data() if hasattr(image, 'get_flattened_data') else image.getdata())
            weight = sum(p[3] for p in pixels)
            if not weight: return None
            return tuple(sum(p[i]*p[3] for p in pixels)/weight*tint[i]/255 for i in range(3))

        for block, facts in sorted(registry.items()):
            if block not in supported_blocks:
                continue
            name = block.split(':', 1)[1]
            map_color = facts['map_color']
            fallback = tuple((map_color >> shift) & 255 for shift in (16,8,0))
            samples = []
            tinted = False
            particle_only = False
            states_path = asset_path(block, 'blockstates') + '.json'
            if states_path in assets:
                states = json.loads(archive.read(states_path))
                for resource in default_models(states, facts['properties']):
                    data = model(resource)
                    textures = {k:(v.get('sprite', '') if isinstance(v, dict) else v) for k,v in data.get('textures', {}).items()}
                    for element in data.get('elements', []):
                        extent = [abs(b-a) for a,b in zip(element['from'], element['to'])]
                        for direction, face in element.get('faces', {}).items():
                            texture = face['texture']
                            texture = texture.get('sprite', '') if isinstance(texture, dict) else texture
                            visited = set()
                            while texture.startswith('#') and texture not in visited:
                                visited.add(texture); texture = textures.get(texture[1:], '')
                            if not texture or texture.startswith('#'): continue
                            tint = (255,255,255)
                            if 'tintindex' in face:
                                # Biome-independent approximate tint; explicitly marked in catalog.
                                if 'tint' in facts:
                                    tint = tuple((facts['tint'] >> shift) & 255 for shift in (16,8,0))
                                elif name == 'redstone_wire':
                                    tint = (76,0,0)  # Default power=0.
                                else:
                                    tint = reference_grass
                                tinted = True
                            color = texture_color(texture, tint)
                            axes = {'up':(0,2),'down':(0,2),'north':(0,1),'south':(0,1),'east':(1,2),'west':(1,2)}.get(direction,(0,1))
                            area = extent[axes[0]]*extent[axes[1]]
                            if color is not None and area > 0: samples.append((color, area))
                    if not samples and data.get('textures', {}).get('particle') and not data.get('elements'):
                        particle = textures['particle']
                        if not particle.startswith('#'):
                            color = texture_color(particle, fallback if name == 'water' else (255,255,255))
                            if color is not None:
                                samples.append((color,1)); particle_only = True
            if 'dye' in facts:
                dye = tuple((facts['dye'] >> shift) & 255 for shift in (16,8,0))
                color = texture_color('entity/banner/base', dye)
                if color is not None: samples = [(color,1)]; particle_only = True
            if name.endswith('_bed'):
                color = texture_color('entity/bed/'+name.removesuffix('_bed'), (255,255,255))
                if color is not None: samples = [(color,1)]; particle_only = True
            if name in ('chest','trapped_chest','ender_chest'):
                color = texture_color('entity/chest/'+('ender' if name == 'ender_chest' else 'normal'), (255,255,255))
                if color is not None: samples = [(color,1)]; particle_only = True
            invisible = facts['air'] or name in INVISIBLE
            if samples and not invisible:
                weight = sum(w for _,w in samples)
                color = tuple(round(sum(c[i]*w for c,w in samples)/weight) for i in range(3))
                source = 'texture_tint_approx' if tinted else 'special_texture_approx' if particle_only else 'model_textures'
            elif not invisible and map_color:
                color, source = fallback, 'map_color_approx'
            else:
                color, source = None, 'invisible_or_no_color'
            catalog[block] = {'rgb':color, 'categories':categories(name,facts), 'source':source,
                              'full_cube':facts['full_cube'], 'falling':facts['falling'],
                              'fluid':facts['fluid'], 'light':facts['light'], 'air':facts['air'], 'random_ticks':facts['random_ticks']}
    palette = {block:entry['rgb'] for block,entry in catalog.items() if entry['rgb'] is not None}
    output = ROOT/'core-server/src/su2mc_core/palette.py'
    lines = ['"""Minecraft 1.21.10 vanilla registry; generated RGB/metadata, no PNGs."""',
             f'PALETTE_VERSION = "{args.palette_version}"',
             f'CATEGORY_LABELS = {CATEGORY_LABELS!r}', 'CATALOG = {']
    lines.extend(f'    {block!r}: {entry!r},' for block,entry in catalog.items())
    safe_categories = {'concrete', 'wool', 'glazed_terracotta', 'stone', 'wood', 'earth', 'terracotta', 'glass', 'metal'}
    unsafe_blocks = {
        'minecraft:barrier', 'minecraft:bedrock', 'minecraft:command_block',
        'minecraft:chain_command_block', 'minecraft:repeating_command_block',
        'minecraft:jigsaw', 'minecraft:lava', 'minecraft:moving_piston',
        'minecraft:spawner', 'minecraft:structure_block', 'minecraft:structure_void',
        'minecraft:tnt', 'minecraft:water', 'minecraft:reinforced_deepslate',
        'minecraft:obsidian', 'minecraft:netherite_block',
        'minecraft:infested_chiseled_stone_bricks', 'minecraft:infested_cobblestone',
        'minecraft:infested_cracked_stone_bricks', 'minecraft:infested_deepslate',
        'minecraft:infested_mossy_stone_bricks', 'minecraft:infested_stone',
        'minecraft:infested_stone_bricks',
    }
    allowlist = {
        block for block, entry in catalog.items()
        if entry['rgb'] is not None
        and entry['full_cube'] and not entry['air'] and not entry['falling']
        and not entry['fluid'] and not entry['random_ticks'] and entry['light'] == 0
        and not {'functional', 'lighting', 'partial', 'fluids'}.intersection(entry['categories'])
        and safe_categories.intersection(entry['categories'])
        and block not in unsafe_blocks
    }
    lines.extend([
        '}',
        "PALETTE = {block: entry['rgb'] for block, entry in CATALOG.items() if entry['rgb'] is not None}",
        f"SAFE_BUILDING_CATEGORIES = frozenset({tuple(sorted(safe_categories))!r})",
        f"UNSAFE_BLOCKS = frozenset({tuple(sorted(unsafe_blocks))!r})",
        "BLOCK_ALLOWLIST = frozenset(",
        "    block for block, entry in CATALOG.items()",
        "    if block in PALETTE",
        "    and not entry['air']",
        "    and entry['full_cube']",
        "    and not entry['falling']",
        "    and not entry['fluid']",
        "    and not entry['random_ticks']",
        "    and entry['light'] == 0",
        "    and not {'functional', 'lighting', 'partial', 'fluids'}.intersection(entry['categories'])",
        "    and SAFE_BUILDING_CATEGORIES.intersection(entry['categories'])",
        "    and block not in UNSAFE_BLOCKS",
        ")",
        "CATEGORY_BLOCKS = {",
        "    category: tuple(block for block in PALETTE",
        "                    if block in BLOCK_ALLOWLIST and category in CATALOG[block]['categories'])",
        "    for category in CATEGORY_LABELS",
        "}",
        '',
    ])
    output.write_text('\n'.join(lines), encoding='utf-8')
    print(f'Registered {len(catalog)} blocks; {len(palette)} colored candidates; {len(catalog)-len(palette)} non-colorable records')
    print({category:sum(category in catalog[b]['categories'] for b in palette) for category in CATEGORY_LABELS})
    print('Fallbacks:', {source:sum(c['source']==source for c in catalog.values()) for source in {c['source'] for c in catalog.values()}})
    swatches = {block: list(entry['rgb']) for block, entry in catalog.items()
                if block in allowlist}
    swatch_path = ROOT / 'su-plugin' / 'su2mc' / 'materials' / 'stable_swatches.json'
    swatch_path.parent.mkdir(parents=True, exist_ok=True)
    swatch_path.write_text(json.dumps({
        'palette_version': args.palette_version,
        'category': 'stable',
        'blocks': swatches,
    }, ensure_ascii=False, separators=(',', ':')), encoding='utf-8')
    print(f'Stable swatches: {len(swatches)} -> {swatch_path}')
    java_allowlist = ROOT/'mc-mod/src/main/resources/su2mc-safe-blocks.txt'
    java_allowlist.parent.mkdir(parents=True, exist_ok=True)
    java_allowlist.write_text('\n'.join(sorted(allowlist))+'\n', encoding='utf-8')

if __name__ == '__main__': main()
