#!/usr/bin/env python3
"""Fail a release if layout XML references an app View class absent from all DEX files."""
from pathlib import Path
import re
import sys
import zipfile

apk = Path(sys.argv[1])
root = Path(__file__).resolve().parents[2]
layout_dir = root / 'app/src/main/res'
classes = set()
for layout in layout_dir.glob('layout*/*.xml'):
    text = layout.read_text(encoding='utf-8')
    classes.update(re.findall(r'<(com\.github\.avbox\.osc\.[A-Za-z0-9_.$]+)', text))
if not classes:
    print('No app-owned XML view classes found')
    sys.exit(0)
with zipfile.ZipFile(apk) as z:
    dex_data = b'\n'.join(z.read(n) for n in z.namelist() if n.endswith('.dex'))
missing = []
for name in sorted(classes):
    descriptor = name.replace('.', '/').encode()
    present = descriptor in dex_data
    print(('OK ' if present else 'MISSING ') + name)
    if not present:
        missing.append(name)
if missing:
    print('::error::Release APK is missing XML-inflated classes: ' + ', '.join(missing))
    sys.exit(1)