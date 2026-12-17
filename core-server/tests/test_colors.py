import json
import hashlib
import unittest
from pathlib import Path
from su2mc_core.colors import nearest, to_lab, rgb, rgba, candidates, delta_e_2000, TRANSPARENT_GLASS_BLOCKS
from su2mc_core.colors import color_or_block
from su2mc_core.palette import PALETTE, CATALOG, CATEGORY_BLOCKS, BLOCK_ALLOWLIST
import test_engine
from test_engine import cube, instance

class ColorMathTests(unittest.TestCase):
    def test_d65_reference_values(self):
        for actual, expected in zip(to_lab((255,0,0)), (53.2408,80.0925,67.2032)):
            self.assertAlmostEqual(actual, expected, places=3)
        self.assertEqual(to_lab((0,0,0)), (0,0,0))
        for actual, expected in zip(to_lab((255,255,255)), (100,0,0)):
            self.assertAlmostEqual(actual, expected, places=3)

    def test_palette_round_trip_and_family_filter(self):
        self.assertEqual(len(CATALOG), 1166)
        self.assertEqual(len(PALETTE), 1159)
        for block, color in PALETTE.items():
            if block not in BLOCK_ALLOWLIST:
                continue
            mapped, distance = nearest(color, ('all',))
            self.assertEqual(PALETTE[mapped], color)
            self.assertAlmostEqual(distance, 0)
        self.assertTrue(nearest((255,0,0), ('wool',))[0].endswith('_wool'))

    def test_categories_cover_all_and_exclude_invisible(self):
        self.assertEqual(set(candidates(('all',))), set(BLOCK_ALLOWLIST))
        self.assertIn('minecraft:oak_planks', CATEGORY_BLOCKS['wood'])
        self.assertIn('minecraft:stone', CATEGORY_BLOCKS['stone'])
        self.assertIn('minecraft:glass', CATEGORY_BLOCKS['glass'])
        self.assertNotIn('minecraft:water', candidates(('all',)))
        self.assertNotIn('minecraft:oak_leaves', candidates(('all',)))
        self.assertIn('minecraft:sea_lantern', candidates(('all',)))
        self.assertIn('minecraft:sea_lantern', CATEGORY_BLOCKS['lighting'])
        self.assertIn('minecraft:hay_block', CATEGORY_BLOCKS['plants'])
        self.assertIn('minecraft:bone_block', CATEGORY_BLOCKS['functional'])
        self.assertEqual(set(candidates(('all',))), set(candidates(('stable',))))
        for block in candidates(('stable',)):
            entry=CATALOG[block]
            self.assertTrue(entry['full_cube'])
            self.assertFalse(entry['fluid'] or entry['falling'] or entry['random_ticks'])
        self.assertNotIn('minecraft:air', PALETTE)
        self.assertNotIn('minecraft:barrier', PALETTE)
        self.assertIsNone(CATALOG['minecraft:barrier']['rgb'])

    def test_allowlist_excludes_dangerous_blocks_and_exact_colors(self):
        dangerous = {
            'minecraft:tnt', 'minecraft:command_block', 'minecraft:bedrock',
            'minecraft:lava', 'minecraft:water', 'minecraft:spawner',
            'minecraft:structure_block',
        }
        self.assertTrue(dangerous.isdisjoint(BLOCK_ALLOWLIST))
        self.assertTrue(dangerous.isdisjoint(candidates(('all',))))
        for block in (
            'minecraft:reinforced_deepslate', 'minecraft:obsidian',
            'minecraft:netherite_block', 'minecraft:infested_stone',
            'minecraft:infested_chiseled_stone_bricks',
            'minecraft:infested_cobblestone',
            'minecraft:infested_cracked_stone_bricks',
            'minecraft:infested_deepslate',
            'minecraft:infested_mossy_stone_bricks',
            'minecraft:infested_stone_bricks',
            'minecraft:frosted_ice',
            'minecraft:suspicious_sand',
            'minecraft:suspicious_gravel',
        ):
            self.assertNotIn(block, BLOCK_ALLOWLIST)
        for block in dangerous:
            with self.subTest(block=block), self.assertRaises(ValueError):
                color_or_block(block, set(BLOCK_ALLOWLIST))

    def test_java_allowlist_and_sketchup_swatches_match_python(self):
        root = Path(__file__).resolve().parents[2]
        java = set((root/'mc-mod/src/main/resources/su2mc-safe-blocks.txt').read_text('utf-8').splitlines())
        swatches = json.loads((root/'su-plugin/su2mc/materials/stable_swatches.json').read_text('utf-8'))['blocks']
        self.assertEqual(java, set(BLOCK_ALLOWLIST))
        self.assertEqual(set(swatches), set(BLOCK_ALLOWLIST))

    def test_allowlisted_rgb_snapshot_stays_stable(self):
        encoded=json.dumps(
            {block: PALETTE[block] for block in sorted(BLOCK_ALLOWLIST)},
            separators=(',',':'),
        ).encode()
        self.assertEqual(
            hashlib.sha256(encoded).hexdigest(),
            '14eb9644df5e73dcf728c1be0e4c7a44bb87d55a9f66d6cd1576a0a42c46f7bf',
        )

    def test_broader_palette_never_increases_color_distance(self):
        for color in ((38,76,91),(113,95,80),(230,161,14),(200,210,110)):
            basic=nearest(color, ('concrete','wool','glazed_terracotta'))[1]
            self.assertLessEqual(nearest(color, ('all',))[1], basic)
            self.assertLessEqual(nearest(color, ('stable',))[1], basic)
        for groups in ((), ('missing',)):
            with self.assertRaises(ValueError): candidates(groups)

    def test_reject_invalid_rgb(self):
        for color in ([True,0,0], [256,0,0], [1,2], [1.0,2,3]):
            with self.assertRaises(ValueError): rgb(color)

    def test_exclude_falling_and_fluid(self):
        without_falling = candidates(('all',), ('falling',))
        self.assertNotIn('minecraft:sand', without_falling)
        self.assertNotIn('minecraft:gravel', without_falling)
        without_fluid = candidates(('all',), ('fluid',))
        self.assertNotIn('minecraft:water', without_fluid)
        self.assertNotIn('minecraft:lava', without_fluid)
        self.assertTrue(candidates(('earth',), ('falling', 'fluid')))
        self.assertTrue(candidates(('full_cube',), ('falling', 'fluid')))
        with self.assertRaises(ValueError):
            candidates(('all',), ('gravity',))

    def test_ciede2000_reference_values(self):
        # Sharma, Wu, Dalal (2005) Table 1 pair 1: L*a*b* -> dE00 = 2.0425
        self.assertAlmostEqual(
            delta_e_2000((50.0, 2.6772, -79.7751), (50.0, 0.0, -82.7485)),
            2.0425,
            places=4,
        )
        self.assertEqual(delta_e_2000((50.0, 10.0, -20.0), (50.0, 10.0, -20.0)), 0.0)

    def test_alpha_aware_glass_matching(self):
        blue_glass_rgb = list(PALETTE['minecraft:blue_stained_glass'])
        # Translucent RGBA (< 0.85 alpha) prefers transparent glass when available.
        mapped_glass, _ = nearest(tuple(blue_glass_rgb + [128]), ('all',))
        self.assertIn(mapped_glass, TRANSPARENT_GLASS_BLOCKS)
        self.assertEqual(mapped_glass, 'minecraft:blue_stained_glass')
        # Opaque RGBA (>= 0.85 alpha) avoids transparent glass when opaque candidates exist.
        mapped_opaque, _ = nearest(tuple(blue_glass_rgb + [255]), ('all',))
        self.assertNotIn(mapped_opaque, TRANSPARENT_GLASS_BLOCKS)
        # When glass is unchecked, translucent gracefully falls back to opaque candidates.
        mapped_no_glass, _ = nearest(tuple(blue_glass_rgb + [128]), ('concrete', 'wool'))
        self.assertNotIn(mapped_no_glass, TRANSPARENT_GLASS_BLOCKS)
        # When only glass is selected, opaque gracefully falls back to glass.
        mapped_only_glass, _ = nearest(tuple(blue_glass_rgb + [255]), ('glass',))
        self.assertIn(mapped_only_glass, CATEGORY_BLOCKS['glass'])
        # rgba() validates 3- or 4-element 0..255 int sequences.
        self.assertEqual(rgba([10, 20, 30]), ((10, 20, 30), None))
        self.assertEqual(rgba([10, 20, 30, 128]), ((10, 20, 30), 128))
        for bad in ([10, 20], [10, 20, 30, 256], [10, 20, 30, True], [10, 20, 30, 40, 50]):
            with self.assertRaises(ValueError):
                rgba(bad)

class ColorEngineTests(unittest.TestCase):
    setUp = test_engine.EngineTests.setUp
    scene = test_engine.EngineTests.scene
    initial = test_engine.EngineTests.initial
    drain = test_engine.EngineTests.drain
    def test_color_patch_reuses_geometry_and_only_resubmits_changed_blocks(self):
        mesh = cube(3); mesh['colors'] = [[207,213,214]] * 12
        self.engine.scene(self.scene(mode='color', meshes={'cube':mesh}, instances={'a':instance()}))
        self.drain(); old = dict(self.engine.desired)
        count = self.engine.metrics['recomputed_instances']
        colors = list(mesh['colors']); colors[0] = list(PALETTE['minecraft:red_concrete'])
        self.engine.scene(self.scene(mode='color', mesh_colors={'cube':colors}))
        ops = self.drain()
        changed = {p for p in old if old[p] != self.engine.desired[p]}
        self.assertTrue(changed)
        self.assertLess(len(changed), 26)
        self.assertEqual({tuple(op['pos']) for op in ops}, changed)
        self.assertIn('minecraft:red_concrete', {op['block'] for op in ops})
        self.assertEqual(self.engine.metrics['recomputed_instances'], count)
        self.assertEqual(self.engine.metrics['mesh_uploads'], 1)

    def test_inheritance_override_overlap_delete_and_mode_change(self):
        red = list(PALETTE['minecraft:red_concrete']); blue = list(PALETTE['minecraft:blue_concrete'])
        a = {**instance(), 'color':red}; b = {**instance(), 'color':blue}
        self.engine.scene(self.scene(mode='color', meshes={'cube':cube()}, instances={'a':a,'b':b}))
        self.assertEqual(set(self.engine.desired.values()), {'minecraft:blue_concrete'})
        self.drain(); count=self.engine.metrics['recomputed_instances']
        self.engine.scene(self.scene(mode='color', deleted=['b']))
        self.assertEqual(self.drain()[0]['block'], 'minecraft:red_concrete')
        self.engine.scene(self.scene(mode='single'))
        self.assertEqual(set(self.engine.desired.values()), {'minecraft:white_concrete'})
        self.engine.scene(self.scene(mode='color', mesh_colors={'cube':[blue]*12}))
        self.assertEqual(set(self.engine.desired.values()), {'minecraft:blue_concrete'})
        self.assertEqual(self.engine.metrics['recomputed_instances'], count)

    def test_unpainted_fallback_and_validation_atomicity(self):
        self.initial(mode='color', block='minecraft:stone')
        self.assertEqual(set(self.engine.desired.values()), {'minecraft:stone'})
        for changes in ({'mesh_colors':{'cube':[[1,2,3]]}}, {'palette':[]}, {'mode':'unknown'},
                        {'mesh_colors':{'missing':[None]*12}}, {'instances':{'a':{**instance(),'color':[999,0,0]}}}):
            with self.assertRaises(ValueError): self.engine.scene(self.scene(mode='color', **changes) if 'mode' not in changes else self.scene(**changes))
            self.assertEqual(self.engine.revision, 1)
            self.assertEqual(set(self.engine.desired.values()), {'minecraft:stone'})

    def test_palette_switch_reuses_geometry_and_allows_natural_blocks(self):
        stone=list(PALETTE['minecraft:stone'])
        self.engine.scene(self.scene(mode='color', palette=['stone'], meshes={'cube':cube()},
                                   instances={'a':{**instance(),'color':stone}}))
        self.assertEqual(set(self.engine.desired.values()), {'minecraft:stone'})
        self.drain(); count=self.engine.metrics['recomputed_instances']
        self.engine.scene(self.scene(mode='color', palette=['wool']))
        self.assertTrue(all(block.endswith('_wool') for block in self.engine.desired.values()))
        self.assertEqual(self.engine.metrics['recomputed_instances'], count)
        self.engine.scene(self.scene(mode='single', block='minecraft:oak_planks'))
        self.assertEqual(set(self.engine.desired.values()), {'minecraft:oak_planks'})
        self.assertEqual(self.engine.metrics['recomputed_instances'], count)

    def test_exact_material_id_bypasses_nearest_and_exclude(self):
        mesh = cube()
        mesh['colors'] = ['minecraft:red_concrete'] * 12
        self.engine.scene(self.scene(mode='color', palette=['wool'], exclude=['falling', 'fluid'],
                                     meshes={'cube': mesh}, instances={'a': instance()}))
        self.assertEqual(set(self.engine.desired.values()), {'minecraft:red_concrete'})
        self.assertTrue(any(match['source'] == 'material_id' for match in self.engine.color_matches))
        mixed = cube(3)
        mixed['colors'] = ['minecraft:blue_concrete'] + [list(PALETTE['minecraft:white_wool'])] * 11
        self.engine.scene(self.scene(mode='color', palette=['wool'], meshes={'cube': mixed},
                                     instances={'a': instance()}))
        placed = set(self.engine.desired.values())
        self.assertIn('minecraft:blue_concrete', placed)
        self.assertTrue(any(block.endswith('_wool') for block in placed))
        with self.assertRaises(ValueError):
            bad = cube(); bad['colors'] = ['minecraft:not_a_block'] * 12
            self.engine.scene(self.scene(mode='color', meshes={'cube': bad}, instances={'a': instance()}))

    def test_translucent_rgba_and_multi_category_palette(self):
        glass_rgba = list(PALETTE['minecraft:cyan_stained_glass']) + [100]
        opaque_rgba = list(PALETTE['minecraft:cyan_stained_glass']) + [255]
        mesh = cube(3)
        mesh['colors'] = [glass_rgba] * 6 + [opaque_rgba] * 6
        self.engine.scene(self.scene(
            mode='color',
            palette=['concrete', 'glass', 'lighting'],
            meshes={'cube': mesh},
            instances={'a': instance()},
        ))
        placed = set(self.engine.desired.values())
        self.assertIn('minecraft:cyan_stained_glass', placed)
        self.assertTrue(any(b not in TRANSPARENT_GLASS_BLOCKS for b in placed))
