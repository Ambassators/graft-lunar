#!/usr/bin/env python3
"""List the org.lwjgl (opengl/input) static methods referenced from the constant pools of the classes in the given
jars: 'Owner name desc <tab> count of referencing classes'. Reads bytes only; nothing is loaded or executed.
Usage: glrefs.py out.tsv jar [jar...]"""
import struct, sys, zipfile, collections

def refs(data):
    if data[:4] != b'\xca\xfe\xba\xbe':
        return []
    n = struct.unpack('>H', data[8:10])[0]
    cp = [None] * n
    i, p = 1, 10
    try:
        while i < n:
            t = data[p]
            if t == 1:
                l = struct.unpack('>H', data[p + 1:p + 3])[0]
                cp[i] = ('utf', data[p + 3:p + 3 + l].decode('utf-8', 'replace'))
                p += 3 + l
            elif t in (3, 4):
                p += 5
            elif t in (5, 6):
                p += 9; i += 1
            elif t in (7, 8, 16, 19, 20):
                cp[i] = (t, struct.unpack('>H', data[p + 1:p + 3])[0]); p += 3
            elif t in (9, 10, 11, 12, 17, 18):
                cp[i] = (t,) + struct.unpack('>HH', data[p + 1:p + 5]); p += 5
            elif t == 15:
                p += 4
            else:
                return []
            i += 1
    except (IndexError, struct.error):
        return []
    out = []
    for e in cp:
        if e and e[0] in (10, 11):
            try:
                owner = cp[cp[e[1]][1]][1]
                nt = cp[e[2]]
                out.append((owner, cp[nt[1]][1], cp[nt[2]][1]))
            except (TypeError, IndexError):
                pass
    return out

count = collections.Counter()
users = collections.defaultdict(set)
for jar in sys.argv[2:]:
    z = zipfile.ZipFile(jar)
    for info in z.infolist():
        if not info.filename.endswith('.class'):
            continue
        for owner, name, desc in set(refs(z.read(info))):
            if owner.startswith('org/lwjgl/opengl/') or owner.startswith('org/lwjgl/input/') or owner.startswith('org/lwjgl/util/glu/'):
                k = (owner.split('/')[-1], name, desc)
                count[k] += 1
                users[k].add(jar.split('/')[-1] + '!' + info.filename)
with open(sys.argv[1], 'w') as f:
    for k, c in sorted(count.items()):
        f.write('%s %s %s\t%d\t%s\n' % (k[0], k[1], k[2], c, ' '.join(sorted(users[k])[:3])))
print('distinct LWJGL method refs:', len(count))
