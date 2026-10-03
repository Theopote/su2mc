"""Read-only connection diagnostics; never print the pairing token."""
import json
from pathlib import Path
import urllib.error
import urllib.request


def main():
    path = Path.home() / '.su2mc' / 'connection.json'
    print(f'Pairing file: {path}')
    if not path.exists():
        print('NOT READY: pairing file missing. SketchUp SU2MC -> Start and connect.')
        return 1
    try:
        config = json.loads(path.read_text('utf-8'))
        port = int(config['port'])
        token = config['token']
        if not 1 <= port <= 65535 or not isinstance(token, str) or len(token) < 16:
            raise ValueError('Invalid port/token')
        request = urllib.request.Request(f'http://127.0.0.1:{port}/v1/status',
                                         headers={'Authorization': 'Bearer ' + token})
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(request, timeout=3) as response:
            status = json.load(response)
        print(f'OK: authenticated core reachable on 127.0.0.1:{port}')
        print(f"Core version: {status.get('core_version', 'unknown')}")
        print(f"Minecraft online: {status.get('minecraft_online', 'unknown')}")
        binding = status.get('binding')
        if binding is None:
            print('NEXT: Minecraft singleplayer -> tool right-click block (sets reference and connects).')
        else:
            print(f"World binding present. Anchor: {binding.get('anchor')}")
            print(f"Scene revision: {status.get('revision')}; pending: {status.get('pending')}")
            print('NEXT: SketchUp SU2MC -> Start and connect -> enable automatic sync.')
        return 0
    except urllib.error.HTTPError as error:
        print(f'FAILED: HTTP {error.code}. For 401, ensure both apps use this pairing file.')
    except (OSError, ValueError, KeyError, TypeError) as error:
        print(f'FAILED: {type(error).__name__}. Run start-core.cmd; inspect its console for errors.')
    return 1


if __name__ == '__main__':
    raise SystemExit(main())
