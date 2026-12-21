#!/usr/bin/env python3
"""Validate the manifest, the card templates and the package, and compile the plugin when an Android SDK is present."""
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

root = Path(__file__).resolve().parents[1]
manifest = json.loads((root / 'kiosk-satellite-plugin.json').read_text(encoding='utf-8'))
for _key in ('schemaVersion', 'apiVersion', 'id', 'name', 'version', 'minAppVersion'):
    assert manifest.get(_key), 'manifest is missing ' + _key

# Every expression in the templates must have balanced brackets and quotes.
def check(value, where):
    if isinstance(value, dict):
        for k, v in value.items(): check(v, f'{where}.{k}')
    elif isinstance(value, list):
        for i, v in enumerate(value): check(v, f'{where}[{i}]')
    elif isinstance(value, str) and value.startswith('='):
        depth, quote = 0, None
        for ch in value:
            if quote:
                if ch == quote: quote = None
            elif ch in '\'"': quote = ch
            elif ch in '([': depth += 1
            elif ch in ')]': depth -= 1
            if depth < 0: break
        if depth != 0 or quote:
            raise SystemExit(f'Unbalanced expression at {where}: {value}')
for file in sorted((root / 'assets').rglob('*.json')):
    check(json.loads(file.read_text(encoding='utf-8')), file.name)

# The ks:// links in the templates must name commands the manifest declares.
declared = {c['id'] for c in manifest.get('commands', [])}
for file in sorted((root / 'assets').rglob('*.json')):
    for command in re.findall(r"ks://plugin/" + re.escape(manifest['id']) + r"/([a-z]+)/", file.read_text(encoding='utf-8')):
        if command not in declared:
            raise SystemExit(f'{file.name} runs undeclared command {command}')

sdk_root = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
if sdk_root and (Path(sdk_root) / 'platforms').is_dir():
    from android_sdk import android_platform
    platform = str(android_platform(Path(sdk_root)))
    sources = [*sorted((root / 'sdk/src').rglob('*.java')), *sorted((root / 'src').rglob('*.java'))]
    with tempfile.TemporaryDirectory(prefix='dreame-test-') as out:
        tests = sorted((root / 'tests').rglob('*.java'))
        subprocess.run(['javac', '-encoding', 'UTF-8', '--release', '8', '-cp', platform, '-d', out, *map(str, sources), *map(str, tests)], check=True)
        subprocess.run(['java', '-ea', '-cp', os.pathsep.join([out, platform]), 'DreamePluginTest'], check=True, cwd=root)
        subprocess.run(['java', '-ea', '-cp', os.pathsep.join([out, platform]), 'MapGeometryTest'], check=True, cwd=root)
        subprocess.run(['java', '-ea', '-cp', os.pathsep.join([out, platform]), 'MapMaskTest'], check=True, cwd=root)
    print('Java compiled and tested')
else:
    print('No Android SDK here: Java is compiled by the build step')
print('OK')
