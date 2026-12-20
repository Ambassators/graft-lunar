#!/bin/sh
# Verification of the rebuilt classes and jar against the released jar. Run after tools/build.sh.
cd "$(dirname "$0")/.."
echo "=== (2) class file versions (bytes 4-7: minor, major) of all rebuilt classes"
for f in classes/dev/graft/legacy/*.class; do xxd -s 4 -l 4 -p "$f"; done | sort | uniq -c
echo "=== (1) javap -p -s, released vs rebuilt: lines only in released / only in rebuilt"
anon=""
for f in classes/dev/graft/legacy/*.class; do
	n=$(basename "$f" .class)
	d=$(diff "verify/orig.$n.p.txt" "verify/new/$n.p.txt")
	rem=$(printf '%s\n' "$d" | grep -c '^<'); add=$(printf '%s\n' "$d" | grep -c '^>')
	case "$n" in MGL\$[0-9]*) anon="$anon $rem/$add";; *) echo "  $n: $rem / $add";; esac
done
echo "  anonymous MGL\$1..\$30:$anon"
echo "=== anonymous classes vs released: descriptors, fields; vs baseline build: code"
bad=0
for i in $(seq 1 30); do n="MGL\$$i"
	[ "$(grep 'descriptor:' "verify/orig.$n.p.txt")" = "$(grep 'descriptor:' "verify/new/$n.p.txt")" ] || { echo "  descriptors differ: $n"; bad=1; }
	[ "$(grep -E '^  (final|public|private|static)[^(]*;$' "verify/orig.$n.p.txt")" = "$(grep -E '^  (final|public|private|static)[^(]*;$' "verify/new/$n.p.txt")" ] || { echo "  fields differ: $n"; bad=1; }
	python3 -I tools/insndiff.py "verify/base.$n.c.txt" "verify/new/$n.c.txt" | grep -q . && { echo "  code differs: $n"; bad=1; }
done
echo "  mismatches: $bad"
echo "=== per-method instruction multisets, released vs rebuilt (methods that differ or exist only in released)"
for f in classes/dev/graft/legacy/*.class; do n=$(basename "$f" .class)
	python3 -I tools/insndiff.py "verify/orig.$n.c.txt" "verify/new/$n.c.txt" | grep -E "^  (differs|only in A)" | sed "s/^/  [$n]/"
done | grep -v 'only in A: dev.graft.legacy.MGL\$[0-9]*('
echo "=== same comparison, released vs UNMODIFIED tag source built with the same javac"
for f in classes/dev/graft/legacy/*.class; do n=$(basename "$f" .class)
	python3 -I tools/insndiff.py "verify/orig.$n.c.txt" "verify/base.$n.c.txt" | grep -E "^  (differs|only in A)" | sed "s/^/  [$n]/"
done | grep -v 'only in A: dev.graft.legacy.MGL\$[0-9]*('
echo "=== (3) new public static methods and the LWJGL 2.9.4 class declaring the same name + descriptor"
for n in MGL Programs Mice; do
	python3 -I tools/sigs.py verify/orig.$n.p.txt | sort > verify/o.sig; python3 -I tools/sigs.py verify/new/$n.p.txt | sort > verify/n.sig
	comm -13 verify/o.sig verify/n.sig | while read name desc; do
		owners=$(awk -v n="$name" -v d="$desc" '$2==n && $3==d {printf "%s ", $1}' verify/lwjgl.sigs.txt)
		printf '  %-9s %-18s %-34s %s\n' "$n" "$name" "$desc" "${owners:-*** NOT IN LWJGL ***}"
	done
	echo "  $n: public statics removed: $(comm -23 verify/o.sig verify/n.sig | wc -l | tr -d ' ')"
done
echo "=== jar"
python3 -I tools/jarcmp.py graft-1.8.9-1.1.1.orig.jar graft-1.8.9-1.1.1-lunar.jar | grep -v '^   dev'
for f in classes/dev/graft/legacy/*.class; do n=$(basename "$f"); unzip -p graft-1.8.9-1.1.1-lunar.jar "dev/graft/legacy/$n" | cmp -s - "$f" || echo "  jar entry differs from classes/: $n"; done; echo "  jar entries == classes/: checked $(ls classes/dev/graft/legacy | wc -l | tr -d ' ')"
shasum -a 256 graft-1.8.9-1.1.1.orig.jar graft-1.8.9-1.1.1-lunar.jar "$HOME/.lunarclient/profiles/1.8/mods/forge-1.8.9/graft-1.8.9-1.1.1.jar"
