#!/bin/sh
# Build the patched Graft JAR with JDK 17 and the Gradle-cached LWJGL 2 and Log4j API.
set -eu
cd "$(dirname "$0")/.."
sh tools/build-native.sh
deps="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
cp="graft-1.8.9-1.1.1.orig.jar"
for dep in "$deps"/org.lwjgl.lwjgl/lwjgl/2.9.4-nightly-20150209/*/lwjgl-2.9.4-nightly-20150209.jar \
           "$deps"/org.apache.logging.log4j/log4j-api/2.0-beta9/*/log4j-api-2.0-beta9.jar; do
    cp="$cp:$dep"
done
stage=$(mktemp -d "$PWD/.package.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
mkdir -p "$stage/classes" "$stage/stubs"
javac --release 8 -d "$stage/stubs" $(find build-stubs/src -name '*.java')
javac --release 8 -g -parameters -cp "$cp:$stage/stubs" -d "$stage/classes" src/dev/graft/legacy/*.java
jar=graft-1.8.9-1.1.1-lunar.jar
[ -z "${METALBRIDGE:-}" ] || jar=graft-1.8.9-1.1.1-lunar-private.jar # with another library than native/ gives: not for release
cp graft-1.8.9-1.1.1.orig.jar "$stage/$jar"
zip -q -d "$stage/$jar" natives/libgraft.dylib
JH="${JAVA_HOME:-$(/usr/libexec/java_home)}"
mkdir -p "$stage/natives"
clang -arch arm64 -arch x86_64 -mmacosx-version-min=11.0 -O2 -fobjc-arc -dynamiclib -install_name @rpath/graftbeat.dylib \
    -I"$JH/include" -I"$JH/include/darwin" -framework Foundation -framework IOKit -framework Metal native/graftbeat.m -o "$stage/natives/graftbeat.dylib"
zip -X -q "$stage/$jar" natives/metalbridge.dylib
(cd "$stage" && zip -X -q "$jar" natives/graftbeat.dylib)
(cd native && zip -X -q "$stage/$jar" LICENSE)
(cd src && zip -X -q "$stage/$jar" assets/graft/fixed.metal assets/graft/glass.metal)
(cd "$stage/classes" && zip -X -q "../$jar" dev/graft/legacy/*.class)
mv "$stage/$jar" "$jar"
