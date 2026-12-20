#!/bin/sh
# Builds natives/libgraftpt.dylib (see native/graftpt.m) for arm64 and x86_64. tools/build.sh adds it to the jar.
set -e
cd "$(dirname "$0")/.."
JH="$(/usr/libexec/java_home)"
mkdir -p natives
clang -arch arm64 -arch x86_64 -mmacosx-version-min=11.0 -dynamiclib -fobjc-arc -O2 -Wall \
	-I"$JH/include" -I"$JH/include/darwin" \
	-framework Foundation -framework AppKit -framework Metal -framework QuartzCore \
	-o natives/libgraftpt.dylib native/graftpt.m
codesign -f -s - natives/libgraftpt.dylib
file natives/libgraftpt.dylib
