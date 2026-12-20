#!/usr/bin/env python3
"""For classes in the given jars that reference a given LWJGL method (name, desc), print the class and the set of
LWJGL GL methods it references. Reads constant pools only. Usage: glusers.py name desc jar [jar...]"""
import sys, zipfile, importlib.util, os
spec = importlib.util.spec_from_file_location('glrefs_mod', os.path.join(os.path.dirname(os.path.abspath(__file__)), 'glrefs_lib.py'))
m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
name, desc = sys.argv[1], sys.argv[2]
for jar in sys.argv[3:]:
    z = zipfile.ZipFile(jar)
    for info in z.infolist():
        if not info.filename.endswith('.class'):
            continue
        r = set(m.refs(z.read(info)))
        if any(n == name and d == desc and o.startswith('org/lwjgl/') for o, n, d in r):
            gl = sorted({o.split('/')[-1] + '.' + n for o, n, d in r if o.startswith('org/lwjgl/opengl/')})
            mc = sorted({o for o, n, d in r if o.startswith('net/minecraft/')})[:6]
            short = info.filename if len(info.filename) < 70 else '...' + info.filename[-60:]
            print('%s!%s (%d bytes)' % (os.path.basename(jar)[:12], short, info.file_size))
            print('    GL: ' + ' '.join(gl))
            if mc:
                print('    MC: ' + ' '.join(mc))
