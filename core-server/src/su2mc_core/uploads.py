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

MAX_UPLOAD_BYTES = 64 * 1024 * 1024
MAX_UPLOAD_PARTS = 1024
UPLOAD_TTL_SECONDS = 300


class StreamJsonReader:
    def __init__(self, stream):
        self.stream = stream
        self.buffer = ""
        self.offset = 0

    def _fill(self):
        if self.offset < len(self.buffer):
            return True
        self.buffer = self.stream.read(65536)
        self.offset = 0
        return bool(self.buffer)

    def peek(self):
        return self.buffer[self.offset] if self._fill() else ""

    def take(self):
        value = self.peek()
        if value:
            self.offset += 1
        return value

    def whitespace(self):
        while self.peek() and self.peek().isspace():
            self.take()

    def expect(self, expected):
        self.whitespace()
        if self.take() != expected:
            raise ValueError(f"Expected {expected!r} in scene JSON")

    def value(self):
        self.whitespace()
        first = self.peek()
        if not first:
            raise ValueError("Incomplete scene JSON")
        if first in ("{", "["):
            opener = self.take()
            depth = 1
            pieces = [opener]
            quoted = False
            escaped = False
            while depth:
                char = self.take()
                if not char:
                    raise ValueError("Incomplete scene JSON")
                pieces.append(char)
                if quoted:
                    if escaped:
                        escaped = False
                    elif char == "\\":
                        escaped = True
                    elif char == '"':
                        quoted = False
                elif char == '"':
                    quoted = True
                elif char in ("{", "["):
                    depth += 1
                elif char in ("}", "]"):
                    depth -= 1
            return json.loads("".join(pieces))
        if first == '"':
            pieces = [self.take()]
            escaped = False
            while True:
                char = self.take()
                if not char:
                    raise ValueError("Incomplete JSON string")
                pieces.append(char)
                if escaped:
                    escaped = False
                elif char == "\\":
                    escaped = True
                elif char == '"':
                    break
            return json.loads("".join(pieces))
        pieces = []
        while self.peek() and self.peek() not in ",]} \t\r\n":
            pieces.append(self.take())
        return json.loads("".join(pieces))

    def object_values(self):
        self.expect("{")
        result = {}
        self.whitespace()
        if self.peek() == "}":
            self.take()
            return result
        while True:
            key = self.value()
            if not isinstance(key, str):
                raise ValueError("JSON object key must be a string")
            self.expect(":")
            result[key] = self.value()
            self.whitespace()
            delimiter = self.take()
            if delimiter == "}":
                return result
            if delimiter != ",":
                raise ValueError("Invalid scene JSON object")

    def scene(self):
        self.expect("{")
        result = {}
        self.whitespace()
        if self.peek() == "}":
            self.take()
            return result
        while True:
            key = self.value()
            if not isinstance(key, str):
                raise ValueError("Scene field name must be a string")
            self.expect(":")
            result[key] = self.object_values() if key in ("meshes", "instances", "mesh_colors") else self.value()
            self.whitespace()
            delimiter = self.take()
            if delimiter == "}":
                self.whitespace()
                if self.peek():
                    raise ValueError("Trailing scene JSON data")
                return result
            if delimiter != ",":
                raise ValueError("Invalid scene JSON object")


def load_scene(stream):
    return StreamJsonReader(stream).scene()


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
        self.total_bytes=0
        self.started=False
        self.last_activity=0
        self.cancel_event=threading.Event()

    def close(self):
        self._cleanup()

    def part(self, data):
        identity=(data['session_id'],data['request_id'])
        index=data['index']; text=data['text']
        if not isinstance(identity[1],str) or not 1<=len(identity[1])<=80 or type(index) is not int or index<0 or not isinstance(text,str):
            raise ValueError('Invalid scene segment')
        self.engine.check(identity[0])
        with self.lock:
            if self.identity and time.monotonic()-self.last_activity > UPLOAD_TTL_SECONDS:
                self.identity=None; self.hashes=[]; self.started=False; self.total_bytes=0
                self.path.write_bytes(b'')
            if identity!=self.identity:
                if self.engine.scene_job and self.engine.scene_job['state']=='computing':
                    raise Conflict('Scene computing; retry shortly')
                if index!=0: raise Conflict('Upload restarted; resend from segment zero')
                cleanup_abandoned(tempfile.gettempdir())
                self.identity=identity; self.hashes=[]; self.started=False
                self.total_bytes=0
                self.path.write_bytes(b'')
            self.last_activity=time.monotonic()
            fingerprint=hashlib.sha256(text.encode('utf-8')).hexdigest()
            if index<len(self.hashes):
                if fingerprint!=self.hashes[index]: raise Conflict('Scene segment changed')
            elif index==len(self.hashes) and not self.started:
                encoded=text.encode('utf-8')
                if self.total_bytes+len(encoded)>MAX_UPLOAD_BYTES:
                    raise ValueError(f'Scene upload exceeds {MAX_UPLOAD_BYTES//1024//1024} MiB')
                if len(self.hashes)>=MAX_UPLOAD_PARTS:
                    raise ValueError(f'Scene upload exceeds {MAX_UPLOAD_PARTS} parts')
                with self.path.open('ab') as stream: stream.write(encoded)
                self.hashes.append(fingerprint)
                self.total_bytes+=len(encoded)
            else: raise Conflict('Scene segments must arrive in order')
            return {'received':index}

    def commit(self,data):
        identity=(data['session_id'],data['request_id'])
        with self.lock, self.engine.lock:
            self.engine.check(identity[0])
            if self.identity is not None and time.monotonic()-self.last_activity > UPLOAD_TTL_SECONDS:
                raise Conflict('Scene upload expired; resend from segment zero')
            if identity!=self.identity or type(data['parts']) is not int or data['parts']!=len(self.hashes) or not self.hashes:
                raise Conflict('Scene upload incomplete')
            job=self.engine.scene_job
            if not self.started or (
                job and job.get('state')=='failed'
                and job.get('session_id')==identity[0]
                and job.get('request_id')==identity[1]
            ):
                if self.engine.computing.locked() or (job and job.get('state')=='computing'):
                    raise Conflict('Scene computing; retry shortly')
                self.started=True
                self.cancel_event=threading.Event()
                self.engine.scene_job={'session_id':identity[0],'request_id':identity[1],'state':'computing'}
                self.engine.persist()
                threading.Thread(target=self.compute,args=(identity,self.cancel_event),name='su2mc-voxelize',daemon=True).start()
            return self.engine.status()

    def cancel(self,data):
        identity=(data['session_id'],data['request_id'])
        with self.lock, self.engine.lock:
            self.engine.check(identity[0])
            job=self.engine.scene_job
            if self.engine.cancel_scene(data):
                return self.engine.status()
            if identity!=self.identity or not job or job.get('state')!='computing':
                raise Conflict('No matching scene computation is running')
            self.cancel_event.set()
            return self.engine.status()

    def compute(self,identity,cancel):
        try:
            with self.path.open(encoding='utf-8') as stream: data=load_scene(stream)
            if (data['session_id'],data['request_id'])!=identity: raise ValueError('Scene identity mismatch')
            self.engine.scene(data,cancel=cancel)
            state={'state':'complete'}
        except Exception as error:
            state={'state':'failed','error':str(error)}
        with self.engine.lock:
            self.engine.scene_job={'session_id':identity[0],'request_id':identity[1],**state}
            self.engine.persist()
