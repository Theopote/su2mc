import json
import os
import socket
import re
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from io import StringIO
from pathlib import Path
from types import SimpleNamespace
from http.server import ThreadingHTTPServer
from unittest.mock import Mock, patch
from su2mc_core.engine import Engine, Conflict, digest
from su2mc_core.persistence import replace_snapshot_file as _replace_snapshot_file
from su2mc_core.server import handler_factory
from su2mc_core.uploads import SceneUploads, StagedScene, cleanup_abandoned, load_scene
from su2mc_core.lifecycle import process_alive


class ReliabilityTests(unittest.TestCase):
    @unittest.skipUnless(os.name == 'nt', 'requires Windows')
    def test_windows_snapshot_replaces_existing_file(self):
        with tempfile.TemporaryDirectory() as directory:
            source=Path(directory)/'source.tmp'
            destination=Path(directory)/'snapshot.json'
            source.write_text('new',encoding='utf-8')
            destination.write_text('old',encoding='utf-8')
            _replace_snapshot_file(source,destination)
            self.assertEqual(destination.read_text(encoding='utf-8'),'new')
            self.assertFalse(source.exists())

    def test_windows_snapshot_replacement_and_failure(self):
        move=Mock(return_value=1)
        kernel=Mock(MoveFileExW=move)
        platform=os.name
        windows_os=SimpleNamespace(name='nt',strerror=os.strerror)
        with patch('su2mc_core.persistence.os',windows_os), \
                patch('ctypes.WinDLL',return_value=kernel,create=True) as load:
            self.assertEqual(os.name,platform)
            _replace_snapshot_file('old.tmp','snapshot.json')
            load.assert_called_once_with('kernel32',use_last_error=True)
            move.assert_called_once_with('old.tmp','snapshot.json',9)
            move.return_value=0
            with patch('ctypes.get_last_error',return_value=5,create=True):
                with self.assertRaises(OSError) as raised:
                    _replace_snapshot_file('old.tmp','snapshot.json')
            self.assertEqual(raised.exception.errno,5)
            self.assertEqual(raised.exception.filename,'snapshot.json')

    def test_ack_next_retry_keeps_next_batch_and_rejects_changed_ack(self):
        engine=Engine()
        engine.bind({'session_id':'s','world_id':'w','dimension':'minecraft:overworld','anchor':[0,80,0]})
        engine.ready=True
        engine.desired={(x,80,0):'minecraft:stone' for x in range(4172)}
        engine.remaining=set(engine.desired)
        engine.dispatch_order.extend(engine.desired)
        first=engine.batch('s')
        # Frozen batch size 512; 4172 targets → 8 full batches + 76 remainder.
        ack={'session_id':'s','batch_id':first['batch_id'],'results':['ok']*512}
        reply=engine.ack_next(ack)
        self.assertEqual(reply['pending'],4172 - 512)
        self.assertEqual(len(reply['next']['operations']),512)
        self.assertNotEqual(first['batch_id'],reply['next']['batch_id'])
        self.assertEqual(engine.ack_next(ack)['next'],reply['next'])
        self.assertEqual(engine.metrics['applied'],512)
        with self.assertRaises(Conflict):
            engine.ack_next({**ack,'results':['skipped']*512})
        next_ack={'session_id':'s','batch_id':reply['next']['batch_id'],'results':['skipped']*512}
        third=engine.ack_next(next_ack)
        self.assertEqual(len(third['next']['operations']),512)
        # Drain remaining full batches until remainder.
        current = third
        while len(current['next'].get('operations', [])) == 512:
            bid = current['next']['batch_id']
            current = engine.ack_next({
                'session_id': 's',
                'batch_id': bid,
                'results': ['ok'] * 512,
            })
        remainder = len(current['next']['operations'])
        self.assertEqual(remainder, 76)
        final=engine.ack_next({
            'session_id': 's',
            'batch_id': current['next']['batch_id'],
            'results': ['ok'] * remainder,
        })
        self.assertEqual(final['pending'],0)
        self.assertEqual(final['next']['type'],'idle')

    def test_non_ascii_authorization_returns_401(self):
        handler=handler_factory(Engine(),'token')
        server=ThreadingHTTPServer(('127.0.0.1',0),handler)
        thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        try:
            request=urllib.request.Request(f'http://127.0.0.1:{server.server_port}/v1/status',headers={'Authorization':'Bearer \u00e9'})
            with self.assertRaises(urllib.error.HTTPError) as result:
                urllib.request.urlopen(request,timeout=3)
            self.assertEqual(result.exception.code,401)
        finally:
            server.shutdown();server.server_close();thread.join();handler.uploads.close()

    def test_stale_upload_cleanup_preserves_live_unknown_and_recent_directories(self):
        with tempfile.TemporaryDirectory() as root:
            for name in ('dead','live','recent','unknown'):
                directory=Path(root)/('su2mc-upload-'+name);directory.mkdir()
                if name!='unknown':
                    marker=directory/'owner.json'
                    marker.write_text(json.dumps({'format':'su2mc-upload-v1','pid':123 if name=='live' else 456}))
                    if name!='recent':os.utime(marker,(time.time()-90000,)*2)
            with patch('su2mc_core.uploads.process_alive',side_effect=lambda pid:pid==123):cleanup_abandoned(root)
            self.assertFalse((Path(root)/'su2mc-upload-dead').exists())
            for name in ('live','recent','unknown'):self.assertTrue((Path(root)/('su2mc-upload-'+name)).exists())

    def test_segmented_upload_total_is_bounded_and_scene_json_streams(self):
        engine=Engine()
        engine.bind({'session_id':'s','world_id':'w','dimension':'minecraft:overworld','anchor':[0,80,0]})
        uploads=SceneUploads(engine)
        try:
            with patch('su2mc_core.uploads.MAX_UPLOAD_BYTES', 3):
                with self.assertRaisesRegex(ValueError,'upload exceeds'):
                    uploads.part({'session_id':'s','request_id':'one','index':0,'text':'1234'})
            value={'session_id':'s','meshes':{'cube':{'vertices':[[0,0,0]],'triangles':[]}},
                   'instances':{'a':{'mesh_id':'cube'}},'mesh_colors':{'cube':[None]},'scale':1}
            self.assertEqual(load_scene(StringIO(json.dumps(value))),value)
        finally:
            uploads.close()

    def test_staged_scene_fingerprint_preserves_json_semantics(self):
        text = (
            r'{"z":[1,{"n":1.5}],"meshes":{"old":{}},"unknown":0,'
            r'"meshes":{"\ud800":{"vertices":[],"triangles":[]},'
            r'"x":{"vertices":[],"triangles":[]},"x":{"vertices":[[1,2,3]],"triangles":[]}},'
            r'"unknown":{"a":true},"instances":{},"mesh_colors":{}}'
        )
        expected=json.loads(text)
        with StagedScene(StringIO(text)) as staged:
            self.assertEqual(staged.fingerprint(),digest(expected))
            self.assertEqual(dict(staged['meshes']),expected['meshes'])
            self.assertEqual(staged['unknown'],expected['unknown'])
        with self.assertRaisesRegex(ValueError,'Trailing'):
            StagedScene(StringIO('{} trailing'))

    def test_new_upload_checks_for_abandoned_directories(self):
        engine=Engine()
        engine.bind({'session_id':'s','world_id':'w','dimension':'minecraft:overworld','anchor':[0,80,0]})
        uploads=SceneUploads(engine)
        try:
            with patch('su2mc_core.uploads.cleanup_abandoned') as cleanup:
                first={'session_id':'s','request_id':'one','index':0,'text':'a'}
                uploads.part(first)
                uploads.part(first)
                uploads.part({**first,'index':1,'text':'b'})
                self.assertEqual(cleanup.call_count,1)
                uploads.part({**first,'request_id':'two'})
                self.assertEqual(cleanup.call_count,2)
        finally:
            uploads.close()

    def test_segmented_upload_part_limit_and_expiry(self):
        engine=Engine()
        engine.bind({'session_id':'s','world_id':'w','dimension':'minecraft:overworld','anchor':[0,80,0]})
        uploads=SceneUploads(engine)
        try:
            with patch('su2mc_core.uploads.MAX_UPLOAD_PARTS',1):
                uploads.part({'session_id':'s','request_id':'parts','index':0,'text':'a'})
                with self.assertRaisesRegex(ValueError,'exceeds 1 parts'):
                    uploads.part({'session_id':'s','request_id':'parts','index':1,'text':'b'})
            uploads.last_activity=0
            with patch('su2mc_core.uploads.time.monotonic',return_value=1000), \
                    patch('su2mc_core.uploads.UPLOAD_TTL_SECONDS',1):
                with self.assertRaisesRegex(Conflict,'expired'):
                    uploads.commit({'session_id':'s','request_id':'parts','parts':1})
        finally:
            uploads.close()

    def test_commit_without_segments_is_incomplete_after_long_uptime(self):
        engine=Engine()
        engine.bind({'session_id':'s','world_id':'w','dimension':'minecraft:overworld','anchor':[0,80,0]})
        uploads=SceneUploads(engine)
        try:
            with patch('su2mc_core.uploads.time.monotonic',return_value=1000), \
                    patch('su2mc_core.uploads.UPLOAD_TTL_SECONDS',1):
                with self.assertRaisesRegex(Conflict,'incomplete'):
                    uploads.commit({'session_id':'s','request_id':'missing','parts':1})
        finally:
            uploads.close()

    def test_direct_scene_uses_shared_cancellation_signal(self):
        engine=Engine()
        engine.bind({'session_id':'s','world_id':'w','dimension':'minecraft:overworld','anchor':[0,80,0]})
        uploads=SceneUploads(engine)
        try:
            event=threading.Event()
            engine.direct_cancel_events[('s','direct')]=event
            engine.scene_job={'session_id':'s','request_id':'direct','state':'computing'}
            self.assertTrue(engine.cancel_scene({'session_id':'s','request_id':'direct'}))
            self.assertTrue(event.is_set())
            event.clear()
            uploads.identity=('s','direct')
            self.assertTrue(uploads.cancel(
                {'session_id':'s','request_id':'direct'}
            )['scene_job']['state']=='computing')
            self.assertTrue(event.is_set())
        finally:
            uploads.close()

    def test_segmented_commit_can_be_cancelled_during_voxelization(self):
        engine=Engine()
        engine.bind({'session_id':'s','world_id':'w','dimension':'minecraft:overworld','anchor':[0,80,0]})
        uploads=SceneUploads(engine)
        started=threading.Event()
        def wait_until_cancelled(*args,**kwargs):
            started.set()
            while not kwargs['cancel'].is_set():
                time.sleep(.005)
            raise ValueError('Voxel computation cancelled')
        scene={
            'session_id':'s','request_id':'segmented-cancel','base_revision':0,'replace':True,
            'meshes':{'triangle':{
                'vertices':[[0,0,0],[1,0,0],[0,1,0]],'triangles':[[0,1,2]],
            }},
            'instances':{'one':{
                'mesh_id':'triangle',
                'transform':[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1],
            }},
            'deleted':[],'scale':1,'origin':[0,0,0],'block':'minecraft:stone',
        }
        try:
            with patch('su2mc_core.engine.voxelize',side_effect=wait_until_cancelled):
                uploads.part({
                    'session_id':'s','request_id':'segmented-cancel','index':0,
                    'text':json.dumps(scene),
                })
                uploads.commit({'session_id':'s','request_id':'segmented-cancel','parts':1})
                self.assertTrue(started.wait(5))
                uploads.cancel({'session_id':'s','request_id':'segmented-cancel'})
                deadline=time.monotonic()+5
                while engine.scene_job['state']=='computing' and time.monotonic()<deadline:
                    time.sleep(.005)
            self.assertEqual(engine.scene_job['state'],'failed')
            self.assertIn('cancelled',engine.scene_job['error'].lower())
        finally:
            uploads.close()

    def test_process_liveness(self):
        self.assertTrue(process_alive(os.getpid()))
        self.assertFalse(process_alive(-1))
        child=subprocess.Popen([sys.executable,'-c','pass'])
        child.wait(timeout=5)
        self.assertFalse(process_alive(child.pid))

    def test_replaced_pairing_stops_old_core(self):
        with tempfile.TemporaryDirectory() as directory:
            with socket.socket() as reserve:
                reserve.bind(('127.0.0.1',0));port=reserve.getsockname()[1]
            process=subprocess.Popen([sys.executable,'-m','su2mc_core.server','--port',str(port),'--data-dir',directory],stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True)
            try:
                path=Path(directory)/'connection.json'
                deadline=time.monotonic()+10
                while not path.exists():
                    if process.poll() is not None:self.fail(process.communicate()[1])
                    if time.monotonic()>deadline:self.fail('Core did not publish pairing')
                    time.sleep(.05)
                pairing=json.loads(path.read_text());pairing['port']=port+1
                path.write_text(json.dumps(pairing))
                self.assertEqual(process.wait(timeout=10),0)
            finally:
                if process.poll() is None:process.terminate()
                process.communicate(timeout=5)

    def test_dead_parent_stops_core(self):
        child=subprocess.Popen([sys.executable,'-c','pass']);child.wait(timeout=5)
        with tempfile.TemporaryDirectory() as directory:
            with socket.socket() as reserve:
                reserve.bind(('127.0.0.1',0));port=reserve.getsockname()[1]
            result=subprocess.run([sys.executable,'-m','su2mc_core.server','--port',str(port),'--data-dir',directory,'--parent-pid',str(child.pid)],capture_output=True,text=True,timeout=10)
            self.assertEqual(result.returncode,0,result.stderr)
            self.assertTrue((Path(directory)/'connection.json').exists())

    def test_release_versions_agree(self):
        from su2mc_core import __version__
        root=Path(__file__).resolve().parents[2]
        files={
            'core-server/pyproject.toml':r'version = "([^"\n]+)"',
            'mc-mod/gradle.properties':r'^version=(.+)$',
            'su-plugin/su2mc.rb':r"extension.version = '([^']+)'",
            'su-plugin/su2mc/main.rb':r"VERSION = '([^']+)'",
            'tools/package.py':r'VERSION = "([^"\n]+)"',
            'tools/check_package.py':r"VERSION = '([^']+)'",
        }
        for name,pattern in files.items():
            with self.subTest(file=name):
                self.assertEqual(re.search(pattern,(root/name).read_text('utf-8'),re.M)[1],__version__)
