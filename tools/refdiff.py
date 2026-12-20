#!/usr/bin/env python3
"""Compare two `javap -p -c` dumps per method by the multiset of symbolic references
(methods, fields, classes, constants) and by instruction-mnemonic counts, ignoring
constant-pool indexes, offsets and instruction order. Used to check that the tag source
compiles to the same thing as the released binary despite different javac versions."""
import re, sys, collections

def parse(path):
    methods, cur = {}, None
    for line in open(path, encoding='utf-8', errors='replace'):
        s = line.rstrip('\n')
        m = re.match(r'^  (\S.*\));$|^  (\S.*\)) throws .*;$|^  (static \{\});$', s)
        if m:
            cur = next(g for g in m.groups() if g)
            methods[cur] = collections.Counter()
            continue
        if cur is None:
            continue
        m = re.match(r'^\s+\d+: (\w+)\s*(.*)$', s)
        if not m:
            continue
        op, rest = m.group(1), m.group(2)
        op = {'ldc_w': 'ldc', 'ldc2_w': 'ldc2', 'goto_w': 'goto'}.get(op, op)
        c = rest.find('//')
        if c >= 0:
            methods[cur]['REF ' + op + ' ' + rest[c + 2:].strip()] += 1
    return methods

def main(a, b, only=None):
    A, B = parse(a), parse(b)
    bad = 0
    for k in sorted(set(A) | set(B)):
        if k not in A:
            print('  only in B:', k); bad += 1; continue
        if k not in B:
            print('  only in A:', k); bad += 1; continue
        if A[k] != B[k]:
            d1, d2 = A[k] - B[k], B[k] - A[k]
            print('  differs:', k)
            for x, n in sorted(d1.items()): print('     A+%d %s' % (n, x))
            for x, n in sorted(d2.items()): print('     B+%d %s' % (n, x))
            bad += 1
    return bad

if __name__ == '__main__':
    sys.exit(1 if main(sys.argv[1], sys.argv[2]) else 0)
