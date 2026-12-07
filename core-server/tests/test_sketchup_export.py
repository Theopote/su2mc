"""Regression fixtures exported by SketchUp 26.2.243 / embedded Ruby 3.2.2."""
import json
from pathlib import Path
import unittest
from su2mc_core.engine import Engine


class SketchUpExportTests(unittest.TestCase):
    def setUp(self):
        self.scenes=json.loads((Path(__file__).parent/'fixtures/sketchup2026-scenes.json').read_text('utf-8'))
        self.engine=Engine()
        self.engine.bind({'session_id':'su-test','world_id':'world','dimension':'minecraft:overworld','anchor':[100,80,-40]})
        self.previous={'meshes':{},'instances':{}}

    def apply(self,name):
        scene=self.scenes[name]
        data={'session_id':'su-test','request_id':name,'base_revision':self.engine.revision,
              'replace':False,'origin':[0,0,0],'scale':1,'block':'minecraft:white_concrete',
              'meshes':{k:v for k,v in scene['meshes'].items() if self.previous['meshes'].get(k)!=v},
              'instances':{k:v for k,v in scene['instances'].items() if self.previous['instances'].get(k)!=v},
              'deleted':list(self.previous['instances'].keys()-scene['instances'].keys())}
        self.engine.scene(data);self.previous=scene
        operations=[]
        while True:
            batch=self.engine.batch('su-test')
            if batch['type']=='idle':break
            operations+=batch['operations']
            self.engine.ack({'session_id':'su-test','batch_id':batch['batch_id'],'results':['ok']*len(batch['operations'])})
        return operations

    def test_real_cube_move_overlap_and_delete(self):
        self.assertEqual(len(self.apply('initial')),26)
        # Move only places the new footprint; old cells stay (no auto-release).
        self.assertEqual(len(self.apply('moved')),26)
        self.assertEqual(self.engine.metrics['mesh_uploads'],1)
        self.assertEqual(self.apply('overlap'),[])
        self.assertEqual(self.apply('remaining'),[])
        self.assertEqual(len(self.engine.desired),26)
        self.assertEqual(len(self.engine.acknowledged),52)

    def test_global_origin_maps_to_picked_anchor_without_recentering(self):
        self.apply('initial')
        cells=set(self.engine.acknowledged)
        self.assertIn((100,80,-41),cells)
        self.assertEqual(min(p[0] for p in cells),100)
        self.apply('moved')
        self.assertEqual(min(p[0] for p in self.engine.desired),105)
        self.assertEqual(min(p[1] for p in self.engine.acknowledged),80)

    def test_nested_definition_translation_is_preserved(self):
        self.apply('nested')
        cells=set(self.engine.acknowledged)
        self.assertEqual(len(cells),26)
        self.assertEqual(min(p[0] for p in cells),101)
        self.assertEqual(max(p[2] for p in cells),-43)


if __name__=='__main__': unittest.main()
