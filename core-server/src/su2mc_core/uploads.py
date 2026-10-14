"""Ordered retryable scene uploads, staged on disk and computed off the HTTP thread."""
import hashlib
import json
import tempfile
import shutil
import weakref
import threading
from pathlib import Path
from .engine import Conflict


class SceneUploads:
    def __init__(self, engine):
        self.engine=engine
        self.lock=threading.RLock()
        self.directory=Path(tempfile.mkdtemp(prefix='su2mc-upload-'))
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
