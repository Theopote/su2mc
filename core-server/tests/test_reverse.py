import unittest
import json
import threading
import urllib.request
import urllib.error
from unittest import mock
from http.server import ThreadingHTTPServer
from su2mc_core.server import handler_factory
import su2mc_core.reverse as reverse_mod
from su2mc_core.reverse import mesh_area
from su2mc_core.engine import Engine, Conflict


def row(x, y, z, block='minecraft:stone', opaque=True):
    return {'pos': [x,y,z], 'block': block, 'opaque': opaque}


class ReverseTests(unittest.TestCase):
    def test_wall_merges_and_has_outward_normals(self):
        result = mesh_area({'radius':16, 'blocks':[row(x,y,0) for x in range(10) for y in range(10)]})
        self.assertEqual(result['stats']['exposed_faces'], 240)
        self.assertEqual(len(result['faces']), 6)
        area = 0
        for face in result['faces']:
            a,b,c,_ = face['points']
            u=[b[i]-a[i] for i in range(3)]; v=[c[i]-b[i] for i in range(3)]
            n=[u[1]*v[2]-u[2]*v[1], u[2]*v[0]-u[0]*v[2], u[0]*v[1]-u[1]*v[0]]
            center=[sum(p[i] for p in face['points'])/4 for i in range(3)]
            self.assertGreater(sum(n[i]*(center[i]-[5,5,0.5][i]) for i in range(3)),0)
            area += sum(abs(k) for k in n)
        self.assertEqual(area,240)

    def test_hollow_cube_preserves_cavity(self):
        blocks=[row(x,y,z) for x in range(-1,2) for y in range(-1,2) for z in range(-1,2) if (x,y,z)!=(0,0,0)]
        result=mesh_area({'radius':1,'blocks':blocks})
        self.assertEqual(result['stats']['exposed_faces'],60)
        self.assertEqual(len(result['faces']),12)

    def test_material_boundary_has_no_internal_opaque_faces(self):
        result=mesh_area({'radius':1,'blocks':[row(0,0,0),row(1,0,0,'minecraft:red_concrete')]})
        self.assertEqual(result['stats']['exposed_faces'],10)
        self.assertEqual(len(result['faces']),10)
        self.assertEqual(len(result['materials']),2)

    def test_glass_and_stone_preserve_interface_same_glass_culls(self):
        result=mesh_area({'radius':1,'blocks':[row(0,0,0,'minecraft:glass',False),row(1,0,0)]})
        self.assertEqual(result['stats']['exposed_faces'],12)
        result=mesh_area({'radius':1,'blocks':[row(0,0,0,'minecraft:glass',False),row(1,0,0,'minecraft:glass',False)]})
        self.assertEqual(result['stats']['exposed_faces'],10)
        self.assertEqual(len(result['faces']),6)

    def test_empty_invisible_and_bounds(self):
        self.assertEqual(mesh_area({'radius':1,'blocks':[]})['faces'],[])
        self.assertEqual(mesh_area({'radius':1,'blocks':[row(0,0,0,'minecraft:barrier')]})['stats']['omitted'],1)
        for data in ({'radius':0,'blocks':[]},{'radius':65,'blocks':[]}, {'radius':1,'blocks':[row(2,0,0)]}, {'radius':1,'blocks':[row(0,0,0),row(0,0,0)]}):
            with self.assertRaises(ValueError): mesh_area(data)

    def test_checkerboard_face_limit(self):
        # 17^3 / 2 checkerboard has ~14,739 exposed/merged faces: must now succeed under 100,000 limit.
        blocks=[row(x,y,z) for x in range(-8,9) for y in range(-8,9) for z in range(-8,9) if (x+y+z)%2==0]
        result = mesh_area({'radius':8,'blocks':blocks})
        self.assertGreater(len(result['faces']), 12000)
        # Exceeding MAX_FACES raises a clear error mentioning the configured cap.
        with mock.patch.object(reverse_mod, 'MAX_FACES', 1000):
            with self.assertRaisesRegex(ValueError, '1,000'):
                mesh_area({'radius':8,'blocks':blocks})

    def test_compressed_radius_64_cube(self):
        total=129**3
        data={'radius':64,'palette':[{'block':'minecraft:stone','opaque':True}], 'runs':[[0,total,0]]}
        result=mesh_area(data)
        self.assertEqual(result['stats']['blocks'],total)
        self.assertEqual(result['stats']['exposed_faces'],6*129**2)
        self.assertEqual(len(result['faces']),6)
        self.assertEqual(min(p[0] for f in result['faces'] for p in f['points']),-64)
        self.assertEqual(max(p[0] for f in result['faces'] for p in f['points']),65)
        self.assertLess(len(json.dumps(data)),200)

    def test_compressed_runs_validate_bounds_and_overlap(self):
        base={'radius':1,'palette':[{'block':'minecraft:stone','opaque':True}]}
        for runs in ([[0,28,0]], [[0,2,0],[1,2,0]], [[0,1,1]], [[0,0,0]], [[True,1,0]]):
            with self.assertRaises(ValueError): mesh_area({**base,'runs':runs})
        blocks=[row(-1,-1,-1),row(0,-1,-1),row(1,0,0,'minecraft:red_concrete')]
        compressed={**base,'palette':base['palette']+[{'block':'minecraft:red_concrete','opaque':True}], 'runs':[[0,2,0],[14,1,1]]}
        self.assertEqual(mesh_area(compressed),mesh_area({'radius':1,'blocks':blocks}))

    def test_asymmetric_y_min_shifts_height_above_anchor(self):
        # radius=4 -> side=9; below=1 => y_min=-1, y_max=7 (gives +7 above anchor instead of +4).
        blocks = [row(0, -1, 0), row(0, 7, 0)]
        result = mesh_area({'radius': 4, 'y_min': -1, 'blocks': blocks})
        self.assertEqual(result['y_min'], -1)
        self.assertEqual(result['stats']['blocks'], 2)
        ys = [p[1] for f in result['faces'] for p in f['points']]
        self.assertEqual(min(ys), -1)
        self.assertEqual(max(ys), 8)
        # Compressed runs must decode with the same y_min offset.
        side = 9
        idx_low = (0 + 4) + (-1 - (-1)) * side + (0 + 4) * side * side
        idx_high = (0 + 4) + (7 - (-1)) * side + (0 + 4) * side * side
        compressed = {
            'radius': 4,
            'y_min': -1,
            'palette': [{'block': 'minecraft:stone', 'opaque': True}],
            'runs': [[idx_low, 1, 0], [idx_high, 1, 0]],
        }
        self.assertEqual(mesh_area(compressed), result)
        # Out-of-bounds y (< y_min or > y_max) or invalid y_min must fail.
        for bad in (
            {'radius': 4, 'y_min': -1, 'blocks': [row(0, -2, 0)]},
            {'radius': 4, 'y_min': -1, 'blocks': [row(0, 8, 0)]},
            {'radius': 4, 'y_min': -5, 'blocks': []},
            {'radius': 4, 'y_min': 1, 'blocks': []},
        ):
            with self.assertRaises(ValueError):
                mesh_area(bad)

    def test_queue_session_idempotence_and_ack(self):
        engine=Engine()
        hello={'world_id':'w','dimension':'minecraft:overworld','session_id':'s','anchor':[10,20,30],'owned':[]}
        engine.bind(hello)
        data={'session_id':'s','job_id':'a','radius':1,'blocks':[row(0,0,0)]}
        result=engine.reverse_upload(data)
        self.assertEqual(engine.status()['reverse_pending'],'a')
        self.assertEqual(engine.reverse_get('s')['anchor'],[10,20,30])
        self.assertEqual(engine.reverse_upload(data),result)
        with self.assertRaises(Conflict): engine.reverse_upload({**data,'job_id':'b'})
        with self.assertRaises(Conflict): engine.reverse_get('other')
        engine.reverse_ack({'session_id':'s','job_id':'a'})
        engine.reverse_upload(data)  # Lost upload response after SU receipt must not replay.
        self.assertIsNone(engine.status()['reverse_pending'])
        with self.assertRaises(Conflict): engine.reverse_upload({**data,'blocks':[]})
        engine.reverse_upload({**data,'job_id':'b'})
        engine.bind({**hello,'session_id':'new'})
        self.assertIsNone(engine.status()['reverse_pending'])
        self.assertIsNone(engine.reverse_get('new')['job_id'])

    def test_authenticated_http_roundtrip_and_forward_isolation(self):
        engine=Engine()
        engine.bind({'world_id':'w','dimension':'minecraft:overworld','session_id':'s','anchor':[0,80,0],'owned':[]})
        server=ThreadingHTTPServer(('127.0.0.1',0),handler_factory(engine,'test-token'))
        thread=threading.Thread(target=server.serve_forever,daemon=True); thread.start()
        def request(path, data=None, token='test-token'):
            headers={'Authorization':'Bearer '+token,'X-SU2MC-Client':'sketchup','Origin':'null'}
            req=urllib.request.Request(f'http://127.0.0.1:{server.server_port}'+path,
                                       json.dumps(data).encode() if data is not None else None,headers)
            with urllib.request.urlopen(req,timeout=5) as response: return json.load(response)
        try:
            payload={'session_id':'s','job_id':'http-job','radius':1,'blocks':[row(-1,0,1)]}
            with self.assertRaises(urllib.error.HTTPError) as error: request('/v1/reverse',payload,'wrong')
            self.assertEqual(error.exception.code,401)
            request('/v1/reverse',payload)
            job=request('/v1/reverse?session=s')
            self.assertEqual(len(job['faces']),6)
            self.assertEqual(job['anchor'],[0,80,0])
            self.assertEqual(request('/v1/status')['reverse_pending'],'http-job')
            request('/v1/reverse/ack',{'session_id':'s','job_id':'http-job'})
            self.assertIsNone(request('/v1/reverse?session=s')['job_id'])
            with self.assertRaises(urllib.error.HTTPError) as error: request('/v1/reverse?session=expired')
            self.assertEqual(error.exception.code,409)
            self.assertEqual(engine.revision,0)
            self.assertEqual(engine.desired,{})
            self.assertEqual(engine.acknowledged,{})
        finally:
            server.shutdown(); server.server_close(); thread.join()


if __name__ == '__main__': unittest.main()
