import json
import gc
import random
import threading
import time
import tracemalloc
import unittest
from http.server import ThreadingHTTPServer
from io import StringIO
from urllib.request import Request, urlopen
from unittest.mock import patch
from su2mc_core.engine import Engine, IDENTITY, Conflict
from su2mc_core.geometry import validate_mesh, voxelize, intersects
from su2mc_core.server import handler_factory
from su2mc_core.uploads import SceneUploads, StagedScene, load_scene
from test_engine import cube, instance

class LargeModels(unittest.TestCase):
    def setUp(self):
        self.engine=Engine(); self.engine.bind({'world_id':'large','session_id':'s','dimension':'minecraft:overworld','anchor':[0,80,0]})
    def scene(self,**updates):
        return {'session_id':'s','request_id':'large','base_revision':0,'replace':True,'scale':1,'origin':[0,0,0], 'block':'minecraft:stone','meshes':{'cube':cube()},'instances':{'one':instance(600)},**updates}
    def test_more_than_100000_voxels_is_accepted_and_dispatched_incrementally(self):
        mesh={'vertices':[[0,0,0],[400,0,0],[400,300,0],[0,300,0]],'triangles':[[0,1,2],[0,2,3]]}
        self.engine.scene(self.scene(meshes={'cube':mesh}))
        self.assertGreater(self.engine.status()['target_blocks'],100000)
        self.assertEqual(len(self.engine.batch('s')['operations']),1024)
        self.assertEqual(self.engine.revision,1)
    def test_mesh_and_instance_totals_no_longer_have_preview_caps(self):
        validate_mesh({'vertices':[[0,0,0]]*150001,'triangles':[[0,1,2]]*50001})
        self.engine.scene(self.scene(instances={str(i):instance() for i in range(1001)}))
        self.assertEqual(len(self.engine.instances),1001)
        self.assertEqual(self.engine.status()['target_blocks'],1)
    def test_staged_scenes_match_direct_incremental_and_retry(self):
        direct=Engine()
        direct.bind({'world_id':'large','session_id':'s','dimension':'minecraft:overworld','anchor':[0,80,0]})
        scenes=[
            self.scene(),
            self.scene(request_id='delta',base_revision=1,replace=False,meshes={},
                       instances={'two':instance(10)},deleted=['one'],
                       mode='color',mesh_colors={'cube':[[255,0,0]]*12}),
        ]
        for data in scenes:
            direct.scene(data)
            with StagedScene(StringIO(json.dumps(data))) as staged:
                self.engine.scene(staged,fingerprint=staged.fingerprint())
            self.assertEqual(self.engine.desired,direct.desired)
            self.assertEqual(self.engine.meshes,direct.meshes)
            self.assertEqual(self.engine.instances,direct.instances)
            self.assertEqual(self.engine.last_request,direct.last_request)
            self.engine.scene(data)
            self.assertEqual(self.engine.revision,direct.revision)
            with StagedScene(StringIO(json.dumps(data))) as staged:
                direct.scene(staged,fingerprint=staged.fingerprint())
            self.assertEqual(self.engine.revision,direct.revision)
        changed={**scenes[-1],'scale':2}
        with StagedScene(StringIO(json.dumps(changed))) as staged:
            with self.assertRaises(Conflict):
                self.engine.scene(staged,fingerprint=staged.fingerprint())

    def test_staged_scene_bounds_python_heap_for_large_mesh_sets(self):
        meshes={'cube':cube()}
        for i in range(150):
            meshes[str(i)]={'vertices':[[j,0,0] for j in range(800)],'triangles':[]}
        for all_referenced in (False,True):
            instances={key:{**instance(),'mesh_id':key} for key in meshes} if all_referenced else {'one':instance()}
            text=json.dumps(self.scene(meshes=meshes,instances=instances))
            peaks=[]
            for staged in (False,True):
                gc.collect()
                engine=Engine()
                engine.bind({'world_id':'large','session_id':'s','dimension':'minecraft:overworld','anchor':[0,80,0]})
                tracemalloc.start()
                try:
                    if staged:
                        with StagedScene(StringIO(text)) as scene:
                            engine.scene(scene,fingerprint=scene.fingerprint())
                    else:
                        scene=load_scene(StringIO(text))
                        engine.scene(scene)
                    peaks.append(tracemalloc.get_traced_memory()[1])
                finally:
                    tracemalloc.stop()
                self.assertEqual(len(engine.meshes),len(instances))
            limit=0.8 if all_referenced else 0.55
            self.assertLess(peaks[1],peaks[0]*limit,(all_referenced,len(text),peaks))

    def test_cancelled_staging_and_final_commit_leave_scene_unchanged(self):
        cancelled=threading.Event()
        cancelled.set()
        with self.assertRaisesRegex(ValueError,'cancelled'):
            StagedScene(StringIO(json.dumps(self.scene())),cancelled)
        cancelled.clear()
        with StagedScene(StringIO(json.dumps(self.scene())),cancelled) as staged:
            meshes=staged['meshes']
            cancelled.set()
            with self.assertRaisesRegex(ValueError,'cancelled'):
                next(iter(meshes))
        cancelled.clear()
        def cancel_voxel(*args,**kwargs):
            cancelled.set()
            return {}
        with patch('su2mc_core.engine.voxelize',side_effect=cancel_voxel):
            with self.assertRaisesRegex(ValueError,'cancelled'):
                self.engine.scene(self.scene(),cancel=cancelled)
        self.assertEqual(self.engine.revision,0)
        self.assertEqual(self.engine.desired,{})
    def test_projection_matches_brute_sat_for_sloped_triangles(self):
        rng=random.Random(42)
        for _ in range(25):
            vertices=[[rng.uniform(.1,4.8) for _ in range(3)] for _ in range(3)]
            mesh={'vertices':vertices,'triangles':[[0,1,2]]}
            got=voxelize(mesh,IDENTITY,1,[0,0,0],[0,0,0])
            tri=[(p[0],p[2],-p[1]) for p in vertices]
            from math import floor,ceil
            from itertools import product
            ranges=[range(floor(min(p[i] for p in tri)),ceil(max(p[i] for p in tri))) for i in range(3)]
            expected={p for p in product(*ranges) if intersects(tri,p)}
            self.assertEqual(got,expected)
    def test_segment_retries_background_failure_and_commit_idempotence(self):
        upload=SceneUploads(self.engine)
        try:
            text=json.dumps(self.scene())
            data={'session_id':'s','request_id':'large','index':0,'text':text}
            upload.part(data); upload.part(data)
            with self.assertRaises(Conflict): upload.part({**data,'text':text+' '})
            args={'session_id':'s','request_id':'large','parts':1}
            upload.commit(args)
            deadline=time.monotonic()+5
            while self.engine.scene_job['state']=='computing' and time.monotonic()<deadline: time.sleep(.01)
            self.assertEqual(self.engine.scene_job['state'],'complete')
            upload.commit(args); self.assertEqual(self.engine.revision,1)
            upload.part({'session_id':'s','request_id':'bad','index':0,'text':'{}'})
            upload.commit({'session_id':'s','request_id':'bad','parts':1})
            deadline=time.monotonic()+5
            while self.engine.scene_job['state']=='computing' and time.monotonic()<deadline: time.sleep(.01)
            self.assertEqual(self.engine.scene_job['state'],'failed')
            self.assertEqual(self.engine.revision,1)
            malformed=json.dumps(self.scene(request_id='malformed',base_revision=1))+' trailing'
            upload.part({'session_id':'s','request_id':'malformed','index':0,'text':malformed})
            upload.commit({'session_id':'s','request_id':'malformed','parts':1})
            deadline=time.monotonic()+5
            while self.engine.scene_job['state']=='computing' and time.monotonic()<deadline: time.sleep(.01)
            self.assertEqual(self.engine.scene_job['state'],'failed')
            self.assertIn('Trailing',self.engine.scene_job['error'])
            self.assertEqual(self.engine.revision,1)
        finally: upload.close()
    def test_staging_disk_failure_is_reported_without_committing(self):
        upload=SceneUploads(self.engine)
        try:
            upload.part({'session_id':'s','request_id':'large','index':0,'text':json.dumps(self.scene())})
            with patch('su2mc_core.uploads.sqlite3.connect',side_effect=OSError('temporary storage full')):
                upload.compute(('s','large'),threading.Event())
            self.assertEqual(self.engine.scene_job['state'],'failed')
            self.assertIn('temporary storage full',self.engine.scene_job['error'])
            self.assertEqual(self.engine.revision,0)
        finally:
            upload.close()
    def test_segment_commit_does_not_replace_reserved_direct_job(self):
        upload=SceneUploads(self.engine)
        started=threading.Event()
        release=threading.Event()
        errors=[]
        original_scene=self.engine.scene
        def delayed_scene(*args, **kwargs):
            started.set()
            if not release.wait(5):
                raise TimeoutError("test timed out")
            return original_scene(*args, **kwargs)
        def run_direct():
            try:
                self.engine.scene_direct(self.scene(request_id="direct"))
            except Exception as error:
                errors.append(error)
        try:
            upload.part({'session_id':'s','request_id':'large','index':0,'text':json.dumps(self.scene())})
            with patch.object(self.engine,"scene",side_effect=delayed_scene):
                thread=threading.Thread(target=run_direct)
                thread.start()
                try:
                    self.assertTrue(started.wait(5))
                    with self.assertRaises(Conflict):
                        upload.commit({'session_id':'s','request_id':'large','parts':1})
                    self.assertEqual(self.engine.scene_job["request_id"],"direct")
                    self.assertEqual(self.engine.scene_job["state"],"computing")
                finally:
                    release.set()
                    thread.join(5)
            self.assertFalse(thread.is_alive())
            self.assertEqual(errors,[])
            self.assertEqual(self.engine.scene_job["state"],"complete")
        finally:
            upload.close()
    def test_authenticated_segmented_http_scene_larger_than_8mib(self):
        server=ThreadingHTTPServer(('127.0.0.1',0),handler_factory(self.engine,'large-token'))
        thread=threading.Thread(target=server.serve_forever,daemon=True); thread.start()
        def call(path,data=None):
            req=Request(f'http://127.0.0.1:{server.server_port}'+path,None if data is None else json.dumps(data).encode(),headers={'Authorization':'Bearer large-token','Content-Type':'application/json'})
            with urlopen(req,timeout=10) as reply: return json.load(reply)
        try:
            text=json.dumps({**self.scene(),'test_padding':'x'*(9*1024*1024)})
            parts=[text[i:i+256*1024] for i in range(0,len(text),256*1024)]
            for index,part in enumerate(parts): call('/v1/scene/part',{'session_id':'s','request_id':'large','index':index,'text':part})
            call('/v1/scene/commit',{'session_id':'s','request_id':'large','parts':len(parts)})
            # Allow headroom after heavy prior tests (GC / 9 MiB staging parse).
            deadline=time.monotonic()+60
            while (status:=call('/v1/status'))['scene_job']['state']=='computing' and time.monotonic()<deadline: time.sleep(.01)
            self.assertEqual(status['scene_job']['state'],'complete')
            self.assertEqual(status['target_blocks'],1)
            self.assertEqual(call('/v1/batch?session=s')['operations'][0]['pos'][0],600)
        finally: server.shutdown(); server.server_close(); thread.join()
