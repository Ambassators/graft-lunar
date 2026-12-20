#!/usr/bin/env python3
"""Which LWJGL methods referenced by a jar set (glrefs.py output) have no same-name/descriptor method in Graft.
Usage: missing.py refs.tsv graft.sigs.txt [released.sigs.txt]"""
import sys
def load(p):
    s = set()
    for l in open(p):
        t, n, d = l.split()
        s.add((t, n, d))
    return s
have = load(sys.argv[2])
old = load(sys.argv[3]) if len(sys.argv) > 3 else None
def target(owner):
    if owner == 'Display': return 'Win'
    if owner == 'Mouse': return 'Mice'
    if owner == 'Keyboard': return 'Keys'
    if owner[:3] in ('GL1', 'GL2', 'GL3', 'GL4', 'ARB', 'EXT') or owner[:2] in ('NV',) or owner[:3] == 'AMD' or owner.startswith('APPLE') or owner in ('GLContext', 'Util', 'Project', 'GLU'):
        return 'MGL'
    return None
rows = []
for l in open(sys.argv[1]):
    k, c, users = l.rstrip('\n').split('\t')
    owner, name, desc = k.split(' ')
    t = target(owner)
    if t is None:
        rows.append(('not redirected by Graft', owner, name, desc, c)); continue
    if (t, name, desc) in have:
        if old is not None and (t, name, desc) not in old:
            rows.append(('ADDED by this patch', owner, name, desc, c))
        continue
    rows.append(('MISSING', owner, name, desc, c))
for kind in ('ADDED by this patch', 'MISSING', 'not redirected by Graft'):
    sel = [r for r in rows if r[0] == kind]
    print('== %s: %d' % (kind, len(sel)))
    for r in sel:
        print('   %-22s %-34s %-48s classes=%s' % (r[1], r[2], r[3], r[4]))
