"""Test installed RBZ core in isolation, including pythonw background startup."""
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
VERSION = '0.10.72'


def main():
    with tempfile.TemporaryDirectory(prefix='su2mc-package-') as directory:
        target = Path(directory)
        with zipfile.ZipFile(ROOT / 'dist' / f'su2mc-{VERSION}.rbz') as archive:
            for name in ('su2mc.rb', 'su2mc/main.rb', 'su2mc/service.rb',
                         'su2mc/sync_job.rb', 'su2mc/scene_upload_recovery.rb',
                         'su2mc/document_lifecycle.rb', 'su2mc/incremental.rb',
                         'su2mc/reverse.rb', 'su2mc/panel.html',
                         'su2mc/materials/stable_swatches.json',
                         'su2mc/core/su2mc_core/server.py'):
                archive.getinfo(name)
            main_rb = archive.read('su2mc/main.rb').decode('utf-8')
            if f"VERSION = '{VERSION}'" not in main_rb:
                raise AssertionError(f'RBZ main.rb VERSION pin missing {VERSION}')
            archive.extractall(target)
        with socket.socket() as reserve:
            reserve.bind(('127.0.0.1', 0))
            port = reserve.getsockname()[1]
        data = target / 'data'
        executable = Path(sys.executable).with_name('pythonw.exe')
        if not executable.exists():
            executable = Path(sys.executable)
        environment = {**os.environ, 'PYTHONPATH': str(target / 'su2mc' / 'core')}
        with (target / 'core.log').open('w') as log:
            process = subprocess.Popen([str(executable), '-m', 'su2mc_core.server',
                                        '--port', str(port), '--data-dir', str(data)],
                                       env=environment, cwd=target, stdout=log, stderr=log)
            try:
                opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
                deadline = time.monotonic() + 15
                while time.monotonic() < deadline:
                    if process.poll() is not None:
                        raise RuntimeError('Bundled core exited')
                    try:
                        pairing = json.loads((data / 'connection.json').read_text('utf-8'))
                        headers = {'Authorization': 'Bearer ' + pairing['token'],
                                   'Origin': 'null', 'X-SU2MC-Client': 'sketchup'}
                        with opener.open(urllib.request.Request(
                                f'http://127.0.0.1:{port}/v1/status', headers=headers), timeout=2) as response:
                            status = json.load(response)
                        assert status['protocol'] == 1 and status['binding'] is None
                        assert status['core_version'] == VERSION
                        break
                    except (OSError, ValueError):
                        time.sleep(0.1)
                else:
                    raise RuntimeError('Bundled core did not become ready')
                def post(path, payload):
                    request = urllib.request.Request(f'http://127.0.0.1:{port}{path}',
                        json.dumps(payload).encode(), {**headers, 'Content-Type':'application/json'})
                    with opener.open(request, timeout=3) as response:
                        return json.load(response)
                post('/v1/bind', {'session_id':'package-test', 'world_id':'isolated',
                    'dimension':'minecraft:overworld', 'anchor':[0,80,0]})
                result = post('/v1/scene', {'session_id':'package-test', 'request_id':'color',
                    'base_revision':0, 'mode':'color', 'palette':['concrete'], 'scale':1,
                    'origin':[0,0,0], 'block':'minecraft:stone',
                    'meshes':{'triangle':{'vertices':[[0,0,0],[1,0,0],[0,1,0]],
                                         'triangles':[[0,1,2]], 'colors':[[142,33,33]]}},
                    'instances':{'one':{'mesh_id':'triangle',
                        'transform':[1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1]}}})
                assert result['color_matches'][0]['block'] == 'minecraft:red_concrete'
                assert result['target_blocks'] == 1
                result = post('/v1/scene', {'session_id':'package-test', 'request_id':'full-catalog',
                    'base_revision':1, 'mode':'color', 'palette':['all'], 'scale':1,
                    'origin':[0,0,0], 'block':'minecraft:stone',
                    'mesh_colors':{'triangle':[[126,126,126]]}})
                allowlisted = len((ROOT/'mc-mod/src/main/resources/su2mc-safe-blocks.txt').read_text('utf-8').splitlines())
                assert result['candidate_count'] == allowlisted and result['catalog_count'] == 1166
                assert result['color_matches'][0]['block'] == 'minecraft:stone'
                assert result['metrics']['recomputed_instances'] == 1
                assert len(result['palette_categories']) == 17
                result = post('/v1/heartbeat', {'session_id':'package-test'})
                assert result['minecraft_online'] is True and result['revision'] == 2
                assert result['target_blocks'] == 1 and result['pending'] == 1
                request=urllib.request.Request(f'http://127.0.0.1:{port}/v1/batch?session=package-test',headers=headers)
                with opener.open(request,timeout=3) as response: batch=json.load(response)
                ack={'session_id':'package-test','batch_id':batch['batch_id'],'results':['ok']*len(batch['operations'])}
                result=post('/v1/ack-next',ack)
                assert result['pending']==0 and result['next']['type']=='idle'
                assert post('/v1/ack-next',ack)['next']['type']=='idle'

            finally:
                if process.poll() is None:
                    # Exercise graceful replacement instead of terminating pythonw.
                    pairing_file=data/'connection.json'
                    pairing=json.loads(pairing_file.read_text('utf-8'))
                    pairing['port']=port+1
                    pairing_file.write_text(json.dumps(pairing),encoding='utf-8')
                    try: process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.terminate();process.wait(timeout=10)
                        raise RuntimeError('Bundled core did not stop after pairing replacement')
        print('RBZ extracted core: background startup + authenticated native-Origin HTTP + color mapping + heartbeat + ACK-next retry + graceful replacement passed')


if __name__ == '__main__':
    main()

