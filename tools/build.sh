#!/bin/sh
# Build the patched Graft JAR with JDK 17 and the Gradle-cached LWJGL 2 and Log4j API.
set -eu
cd "$(dirname "$0")/.."
for src in native/graft.m native/shaders.c native/graftpt.m native/shaderdeps.sh tools/build-native.sh; do
    if [ ! -f natives/metalbridge.dylib ] || [ "$src" -nt natives/metalbridge.dylib ]; then
        sh tools/build-native.sh
        break
    fi
done
deps="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
cp="graft-1.8.9-1.1.1.orig.jar"
for dep in "$deps"/org.lwjgl.lwjgl/lwjgl/2.9.4-nightly-20150209/*/lwjgl-2.9.4-nightly-20150209.jar \
           "$deps"/org.apache.logging.log4j/log4j-api/2.0-beta9/*/log4j-api-2.0-beta9.jar; do
    cp="$cp:$dep"
done
stage=$(mktemp -d "$PWD/.package.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/classes" "$stage/stubs"
javac --release 8 -d "$stage/stubs" build-stubs/src/sun/misc/Unsafe.java
javac --release 8 -g -parameters -cp "$cp:$stage/stubs" -d "$stage/classes" src/dev/graft/legacy/*.java
jar=graft-1.8.9-1.1.1-lunar.jar
cp graft-1.8.9-1.1.1.orig.jar "$stage/$jar"
zip -q -d "$stage/$jar" natives/libgraft.dylib
zip -X -q "$stage/$jar" natives/metalbridge.dylib
(cd "$stage/classes" && zip -X -q "../$jar" dev/graft/legacy/*.class)
mv "$stage/$jar" "$jar"
