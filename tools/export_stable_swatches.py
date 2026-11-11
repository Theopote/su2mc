"""Export stable solid-color swatches for the SketchUp materials library."""
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'core-server' / 'src'))

from su2mc_core.palette import CATEGORY_BLOCKS, PALETTE, PALETTE_VERSION  # noqa: E402


def export_swatches(path=None):
    path = Path(path or ROOT / 'su-plugin' / 'su2mc' / 'materials' / 'stable_swatches.json')
    blocks = {
        block: list(PALETTE[block])
        for block in CATEGORY_BLOCKS['stable']
        if block in PALETTE
    }
    payload = {
        'palette_version': PALETTE_VERSION,
        'category': 'stable',
        'blocks': blocks,
    }
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False, separators=(',', ':')), encoding='utf-8')
    return path, len(blocks)


def main():
    path, count = export_swatches()
    print(f'Wrote {count} stable swatches to {path}')


if __name__ == '__main__':
    main()
