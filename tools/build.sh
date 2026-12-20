#!/bin/sh
# Rebuilds classes/ from src/ (Java 8 class files, same debug attributes as the release: -g -parameters),
# re-creates graft-1.8.9-1.1.1-lunar.jar from the pristine copy of the released jar, and runs the checks.
# Usage: sh tools/build.sh (from any copy of this tree)
set -e
cd "$(dirname "$0")/.."
CP="$(cat cp.txt)"
rm -rf classes baseline/classes verify/new && mkdir -p classes baseline/classes verify/new
javac --release 8 -g -parameters -cp "$CP" -d classes src/dev/graft/legacy/*.java 2>&1 | grep -v '^Note:' || true
javac --release 8 -g -parameters -cp "$CP" -d baseline/classes baseline/src/dev/graft/legacy/*.java 2>&1 | grep -v '^Note:' || true
for f in classes/dev/graft/legacy/*.class; do
	n=$(basename "$f" .class)
	# A class that is not in the release (added by a patch) has nothing to compare against.
	if [ -f "orig-classes/dev/graft/legacy/$n.class" ]; then
		javap -p -s -cp orig-classes "dev.graft.legacy.$n" > "verify/orig.$n.p.txt"
		javap -p -c -cp orig-classes "dev.graft.legacy.$n" > "verify/orig.$n.c.txt"
	fi
	if [ -f "baseline/classes/dev/graft/legacy/$n.class" ]; then
		javap -p -s -cp baseline/classes "dev.graft.legacy.$n" > "verify/base.$n.p.txt"
		javap -p -c -cp baseline/classes "dev.graft.legacy.$n" > "verify/base.$n.c.txt"
	fi
	javap -p -s -cp classes "dev.graft.legacy.$n" > "verify/new/$n.p.txt"
	javap -p -c -cp classes "dev.graft.legacy.$n" > "verify/new/$n.c.txt"
done
find classes -name '*.class' -exec touch -t 198001010000.00 {} +
rm -f graft-1.8.9-1.1.1-lunar.jar
cp graft-1.8.9-1.1.1.orig.jar graft-1.8.9-1.1.1-lunar.jar
(cd classes && zip -X -q ../graft-1.8.9-1.1.1-lunar.jar dev/graft/legacy/*.class)
# The second native library (diagnostics, see native/graftpt.m), when it has been built.
if [ -f natives/libgraftpt.dylib ]; then touch -t 198001010000.00 natives/libgraftpt.dylib; zip -X -q graft-1.8.9-1.1.1-lunar.jar natives/libgraftpt.dylib; fi
echo "built: $(ls classes/dev/graft/legacy | wc -l | tr -d ' ') classes"
