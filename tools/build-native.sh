#!/bin/sh
# The one native library is built in the starr repository (sh build.sh there). This only takes the finished file.
set -eu
cd "$(dirname "$0")/.."
from="${METALBRIDGE:-../starr/out/metalbridge.dylib}"
if [ ! -f "$from" ]; then
    echo "Missing $from. Run build.sh in starr first." >&2
    exit 1
fi
mkdir -p natives
cp -p "$from" natives/.metalbridge.new
mv -f natives/.metalbridge.new natives/metalbridge.dylib
