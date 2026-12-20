#!/usr/bin/env python3
"""Print 'name descriptor' for every public static method in a `javap -p -s` dump."""
import re, sys
prev = None
for line in open(sys.argv[1], encoding='utf-8', errors='replace'):
    s = line.strip()
    if s.startswith('descriptor:') and prev:
        m = re.match(r'public static (?:final )?(?:synchronized )?[\w.\[\]$<>?, ]+? (\w+)\(', prev)
        if m:
            print(m.group(1), s.split(':', 1)[1].strip())
    prev = s
