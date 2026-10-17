"""Ordered retryable scene uploads, staged on disk and computed off the HTTP thread."""
import hashlib
import os
import time
import json
import tempfile
import shutil
import weakref
import threading
from pathlib import Path
from .engine import Conflict
from .lifecycle import process_alive


def cleanup_abandoned(root):
    # Only remove directories bearing our marker, older than a day, whose
    # creating process is gone. Never infer ownership from the name alone.
    for directory in Path(root).glob('su2mc-upload-*'):
        marker = directory / 'owner.json'
        try:
            if directory.is_symlink() or directory.is_junction() or not directory.is_dir():
                continue
            owner = json.loads(marker.read_text('utf-8'))
            if not isinstance(owner,dict) or owner.get('format') != 'su2mc-upload-v1' or type(owner.get('pid')) is not int or owner['pid'] <= 0:
                continue
            if time.time() - marker.stat().st_mtime > 86400 and not process_alive(owner['pid']):
                shutil.rmtree(directory)
        except (OSError, ValueError):
            continue


class SceneUploads:
    def __init__(self, engine):
        self.engine=engine
        self.lock=threading.RLock()
        cleanup_abandoned(tempfile.gettempdir())
        self.directory=Path(tempfile.mkdtemp(prefix='su2mc-upload-'))
        (self.directory/'owner.json').write_text(json.dumps({'format':'su2mc-upload-v1','pid':os.getpid()}),encoding='utf-8')
        self._cleanup=weakref.finalize(self,shutil.rmtree,self.directory,ignore_errors=True)
        self.path=self.directory/'scene.json'
        self.identity=None
        self.hashes=[]
        self.started=False

    def close(self):
        self._cleanup()

    def part(self, data):
        identity=(data['session_id'],data['request_id'])
        index=data['index']; text=data['text']
        if not isinstance(identity[1],str) or not 1<=len(identity[1])<=80 or type(index) is not int or index<0 or not isinstance(text,str):
            raise ValueError('Invalid scene segment')
        self.engine.check(identity[0])
        with self.lock:
            if identity!=self.identity:
                if self.engine.scene_job and self.engine.scene_job['state']=='computing':
                    raise Conflict('Scene computing; retry shortly')
                if index!=0: raise Conflict('Upload restarted; resend from segment zero')
                self.identity=identity; self.hashes=[]; self.started=False
                self.path.write_bytes(b'')
            fingerprint=hashlib.sha256(text.encode('utf-8')).hexdigest()
            if index<len(self.hashes):
                if fingerprint!=self.hashes[index]: raise Conflict('Scene segment changed')
            elif index==len(self.hashes) and not self.started:
                with self.path.open('ab') as stream: stream.write(text.encode('utf-8'))
                self.hashes.append(fingerprint)
            else: raise Conflict('Scene segments must arrive in order')
            return {'received':index}

    def commit(self,data):
        identity=(data['session_id'],data['request_id'])
        self.engine.check(identity[0])
        with self.lock:
            if identity!=self.identity or type(data['parts']) is not int or data['parts']!=len(self.hashes) or not self.hashes:
                raise Conflict('Scene upload incomplete')
            if not self.started:
                self.started=True
                self.engine.scene_job={'session_id':identity[0],'request_id':identity[1],'state':'computing'}
                threading.Thread(target=self.compute,args=(identity,),name='su2mc-voxelize',daemon=True).start()
            return self.engine.status()

    def compute(self,identity):
        try:
            with self.path.open(encoding='utf-8') as stream: data=json.load(stream)
            if (data['session_id'],data['request_id'])!=identity: raise ValueError('Scene identity mismatch')
            self.engine.scene(data)
            state={'state':'complete'}
        except Exception as error:
            state={'state':'failed','error':str(error)}
        with self.engine.lock:
            self.engine.scene_job={'session_id':identity[0],'request_id':identity[1],**state}
