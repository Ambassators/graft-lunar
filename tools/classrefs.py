#!/usr/bin/env python3
"""Print the LWJGL method refs (owner name desc) of jar entries whose path ends with the given suffix, marking
whether Graft (sigs file from sigs.py, 'Target name desc' lines) has each. Usage: classrefs.py jar suffix sigs [oldsigs]"""
import sys, zipfile, os, importlib.util
spec = importlib.util.spec_from_file_location('glrefs_mod', os.path.join(os.path.dirname(os.path.abspath(__file__)), 'glrefs_lib.py'))
m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
def load(p):
    return {tuple(l.split()) for l in open(p)}
have = load(sys.argv[3]); old = load(sys.argv[4]) if len(sys.argv) > 4 else have
tmap = {'Display': 'Win', 'Mouse': 'Mice', 'Keyboard': 'Keys'}
z = zipfile.ZipFile(sys.argv[1])
for info in z.infolist():
    if info.filename.endswith(sys.argv[2]):
        print(info.filename[-64:])
        for o, n, d in sorted(set(m.refs(z.read(info)))):
            if o.startswith('org/lwjgl/'):
                s = o.split('/')[-1]
                t = tmap.get(s, 'MGL')
                st = 'ok' if (t, n, d) in old else 'ADDED' if (t, n, d) in have else 'MISSING'
                print('   %-8s %s.%s%s' % (st, s, n, d))
