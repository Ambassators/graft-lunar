#!/usr/bin/env python3
"""Compare two jars entry by entry: names/order, and for each entry CRC, sizes and the raw (still compressed) bytes."""
import sys, zipfile

def raw(z, info):
    f = z.fp
    f.seek(info.header_offset)
    h = f.read(30)
    n, e = int.from_bytes(h[26:28], 'little'), int.from_bytes(h[28:30], 'little')
    f.seek(info.header_offset + 30 + n + e)
    return f.read(info.compress_size)

a, b = zipfile.ZipFile(sys.argv[1]), zipfile.ZipFile(sys.argv[2])
A, B = a.infolist(), b.infolist()
print('entries: %d vs %d; same names in same order: %s' % (len(A), len(B), [i.filename for i in A] == [i.filename for i in B]))
same, changed = 0, []
bi = {i.filename: i for i in B}
for i in A:
    j = bi.get(i.filename)
    if j is None:
        print('MISSING in B:', i.filename); continue
    ident = i.CRC == j.CRC and i.file_size == j.file_size and i.compress_type == j.compress_type and raw(a, i) == raw(b, j) \
        and i.date_time == j.date_time and i.extra == j.extra and i.external_attr == j.external_attr
    if ident:
        same += 1
    else:
        changed.append(i.filename)
print('byte-identical entries (data, CRC, method, time, attrs): %d' % same)
print('changed entries: %d' % len(changed))
for c in changed:
    print('  ', c, a.getinfo(c).file_size, '->', b.getinfo(c).file_size)
extra = [i.filename for i in B if i.filename not in {x.filename for x in A}]
print('entries only in B:', extra)
print('testzip B:', b.testzip())
