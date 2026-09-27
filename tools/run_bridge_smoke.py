"""Isolated Python endpoint for real SketchUp HTTP calls, with a simulated MC consumer.

Start this before tools/sketchup_smoke.rb. It does not connect to any game world.
"""
import json
from pathlib import Path
import secrets
import sys
import threading
import time
from http.server import ThreadingHTTPServer

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'core-server/src'))
from su2mc_core.engine import Engine
from su2mc_core.server import handler_factory

output=ROOT/'.su2mc/sketchup-smoke'
output.mkdir(parents=True,exist_ok=True)
engine=Engine()
engine.bind({'session_id':'sketchup-smoke','world_id':'smoke-only','dimension':'minecraft:overworld','anchor':[100,80,-40]})
token=secrets.token_hex(24)
server=ThreadingHTTPServer(('127.0.0.1',0),handler_factory(engine,token))
(output/'connection.json').write_text(json.dumps({'port':server.server_port,'token':token}),encoding='utf-8')
thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
print('Isolated SketchUp HTTP test ready (no actual Minecraft world)',flush=True)
operations=0
deadline=time.monotonic()+180
try:
    while time.monotonic()<deadline:
        batch=engine.batch('sketchup-smoke')
        if batch['type']=='batch':
            operations+=len(batch['operations'])
            engine.ack({'session_id':'sketchup-smoke','batch_id':batch['batch_id'],'results':['ok']*len(batch['operations'])})
        status=engine.status()
        if status['revision']==5 and status['pending']==0:
            assert status['target_blocks']==26 and status['conflicts']==0
            assert min(p[0] for p in engine.acknowledged)==101
            report={'ok':True,'revisions':5,'operations':operations,'status':status}
            (output/'core-result.json').write_text(json.dumps(report,indent=2),encoding='utf-8')
            print(f'Real SketchUp HTTP: 5 scene revisions accepted; {operations} simulated block operations; target=26',flush=True)
            break
        time.sleep(0.05)
    else:
        raise SystemExit('Timed out waiting for SketchUp startup test')
finally:
    server.shutdown();server.server_close();thread.join()
