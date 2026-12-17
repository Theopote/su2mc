import unittest
import json
import threading
import urllib.request
import urllib.error
from http.server import ThreadingHTTPServer
from su2mc_core.engine import Engine, Conflict, IDENTITY
from su2mc_core.server import handler_factory

class HeartbeatTests(unittest.TestCase):
    def setUp(self):
        self.now = 0
        self.engine = Engine(clock=lambda:self.now)
        self.binding = {'world_id':'world', 'session_id':'session', 'dimension':'minecraft:overworld','anchor':[0,80,0]}
        self.engine.bind(self.binding)

    def test_lease_expires_and_status_read_does_not_extend_it(self):
        from su2mc_core.engine import MC_ONLINE_LEASE_SECONDS
        self.assertTrue(self.engine.status()['minecraft_online'])
        self.now = MC_ONLINE_LEASE_SECONDS
        self.assertTrue(self.engine.status()['minecraft_online'])
        self.now = MC_ONLINE_LEASE_SECONDS + 1
        self.assertFalse(self.engine.status()['minecraft_online'])
        self.assertEqual(self.engine.status()['binding'], self.binding)
        self.assertTrue(self.engine.heartbeat({'session_id':'session'})['minecraft_online'])
        self.now = MC_ONLINE_LEASE_SECONDS + 1 + MC_ONLINE_LEASE_SECONDS + 1
        self.assertFalse(self.engine.status()['minecraft_online'])

    def test_paused_keepalive_preserves_scene_and_inflight_batch(self):
        self.engine.scene({'session_id':'session','request_id':'one','base_revision':0,'scale':1,
            'origin':[0,0,0],'block':'minecraft:stone',
            'meshes':{'tri':{'vertices':[[0,0,0],[1,0,0],[0,1,0]],'triangles':[[0,1,2]]}},
            'instances':{'a':{'mesh_id':'tri','transform':IDENTITY}}})
        batch = self.engine.batch('session')
        for timestamp in (5,10,15,20):
            self.now=timestamp
            status=self.engine.heartbeat({'session_id':'session'})
            self.assertTrue(status['minecraft_online'])
            self.assertEqual(status['revision'],1)
            self.assertEqual(status['pending'],1)
            self.assertEqual(self.engine.inflight,batch)
        from su2mc_core.engine import MC_ONLINE_LEASE_SECONDS
        # Last heartbeat/batch at t=20; expire strictly after the inclusive lease window.
        self.now = 20 + MC_ONLINE_LEASE_SECONDS + 1
        with self.assertRaises(Conflict):self.engine.heartbeat({'session_id':'old-session'})
        self.assertFalse(self.engine.status()['minecraft_online'])
        self.assertEqual(self.engine.batch('session'),batch)
        self.assertTrue(self.engine.status()['minecraft_online'])
        self.now = 20 + MC_ONLINE_LEASE_SECONDS + 10
        self.engine.ack({'session_id':'session','batch_id':batch['batch_id'],'results':['ok']})
        self.assertTrue(self.engine.status()['minecraft_online'])
        self.assertEqual(self.engine.status()['pending'],0)

    def test_authenticated_http_keepalive_and_stale_session(self):
        from su2mc_core.engine import MC_ONLINE_LEASE_SECONDS
        server=ThreadingHTTPServer(('127.0.0.1',0),handler_factory(self.engine,'test-token'))
        thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        try:
            self.now = MC_ONLINE_LEASE_SECONDS + 1
            url=f'http://127.0.0.1:{server.server_port}/v1/heartbeat'
            def request(session,token='test-token'):
                req=urllib.request.Request(url,json.dumps({'session_id':session}).encode(),
                    {'Authorization':'Bearer '+token,'Content-Type':'application/json'})
                with urllib.request.urlopen(req,timeout=2) as response:return json.load(response)
            for session,token,code in [('session','wrong',401),('old-session','test-token',409)]:
                with self.assertRaises(urllib.error.HTTPError) as result:request(session,token)
                self.assertEqual(result.exception.code,code)
                self.assertFalse(self.engine.status()['minecraft_online'])
            self.assertTrue(request('session')['minecraft_online'])
        finally:
            server.shutdown();server.server_close();thread.join()
