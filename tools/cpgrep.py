#!/usr/bin/env python3
"""Find classes in jars whose constant pool has a UTF8 entry containing the given substring; print class name, the
matching constants (first few), LWJGL GL methods referenced, and net/minecraft owners referenced. Bytes only.
Usage: cpgrep.py substring jar [jar...]"""
import sys, zipfile, os, struct, importlib.util
spec = importlib.util.spec_from_file_location('glrefs_mod', os.path.join(os.path.dirname(os.path.abspath(__file__)), 'glrefs_lib.py'))
m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)

def utf8s(data):
    out = []
    if data[:4] != b'\xca\xfe\xba\xbe':
        return out
    n = struct.unpack('>H', data[8:10])[0]
    i, p = 1, 10
    try:
        while i < n:
            t = data[p]
            if t == 1:
                l = struct.unpack('>H', data[p + 1:p + 3])[0]
                out.append(data[p + 3:p + 3 + l].decode('utf-8', 'replace')); p += 3 + l
            elif t in (3, 4): p += 5
            elif t in (5, 6): p += 9; i += 1
            elif t in (7, 8, 16, 19, 20): p += 3
            elif t in (9, 10, 11, 12, 17, 18): p += 5
            elif t == 15: p += 4
            else: return out
            i += 1
    except (IndexError, struct.error):
        pass
    return out

needle = sys.argv[1]
for jar in sys.argv[2:]:
    z = zipfile.ZipFile(jar)
    for info in z.infolist():
        if not info.filename.endswith('.class'):
            continue
        data = z.read(info)
        if needle.encode() not in data:
            continue
        us = [u for u in utf8s(data) if needle in u]
        if not us:
            continue
        r = set(m.refs(data))
        gl = sorted({o.split('/')[-1] + '.' + n for o, n, d in r if o.startswith('org/lwjgl/opengl/')})
        mc = sorted({o.split('/')[-1] for o, n, d in r if o.startswith('net/minecraft/') or o.startswith('com/mojang/')})
        short = info.filename if len(info.filename) < 80 else '...' + info.filename[-70:]
        print('%s!%s (%d b)' % (os.path.basename(jar)[:10], short, info.file_size))
        print('    match: ' + ' | '.join(sorted(set(u[:90] for u in us))[:4]))
        if gl: print('    GL: ' + ' '.join(gl))
        if mc: print('    MC: ' + ' '.join(mc[:14]))
