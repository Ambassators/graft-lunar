#!/usr/bin/env python3
"""Stricter than refdiff.py: per method, compare the multiset of *all* instructions
(opcode + operand; constant-pool operands by their symbolic text; branch targets and
switch targets dropped, switch case keys kept). Insensitive only to code offsets,
constant-pool numbering and instruction order. Usage: insndiff.py A.c.txt B.c.txt"""
import re, sys, collections

BR = re.compile(r'^(if\w*|goto|goto_w|jsr|jsr_w)$')

def parse(path):
    methods, cur, insw = {}, None, False
    for line in open(path, encoding='utf-8', errors='replace'):
        s = line.rstrip('\n')
        m = re.match(r'^  (\S.*\))( throws .*)?;$|^  (static \{\});$', s)
        if m:
            cur = m.group(1) or m.group(3)
            methods[cur] = collections.Counter()
            insw = False
            continue
        if cur is None:
            continue
        if insw:
            if s.strip() == '}':
                insw = False
                continue
            k = s.strip().split(':')[0]
            methods[cur]['CASE ' + k] += 1
            continue
        m = re.match(r'^\s+\d+: (\w+)\s*(.*)$', s)
        if not m:
            continue
        op, rest = m.group(1), m.group(2).strip()
        op = {'ldc_w': 'ldc', 'ldc2_w': 'ldc', 'goto_w': 'goto'}.get(op, op)
        if op in ('tableswitch', 'lookupswitch'):
            insw = True
            methods[cur][op] += 1
            continue
        if BR.match(op):
            methods[cur][op] += 1
            continue
        c = rest.find('//')
        if c >= 0:
            operand = rest[c + 2:].strip()
        else:
            operand = rest
        methods[cur][(op + ' ' + operand).strip()] += 1
    return methods

def main(a, b):
    A, B = parse(a), parse(b)
    bad = 0
    for k in sorted(set(A) | set(B)):
        if k not in A:
            print('  only in B: %s  (%d insns)' % (k, sum(B[k].values()))); bad += 1; continue
        if k not in B:
            print('  only in A: %s  (%d insns)' % (k, sum(A[k].values()))); bad += 1; continue
        if A[k] != B[k]:
            d1, d2 = A[k] - B[k], B[k] - A[k]
            print('  differs: %s' % k)
            for x, n in sorted(d1.items()): print('     A+%d %s' % (n, x))
            for x, n in sorted(d2.items()): print('     B+%d %s' % (n, x))
            bad += 1
    return bad

if __name__ == '__main__':
    sys.exit(1 if main(sys.argv[1], sys.argv[2]) else 0)
