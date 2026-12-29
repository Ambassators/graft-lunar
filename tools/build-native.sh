#!/bin/sh
# natives/metalbridge.dylib, universal, from native/. starr builds a version of its own from its own copy of these sources;
# the two never share a file. METALBRIDGE=<file> takes a finished library instead (build.sh then names the jar -private).
# graft.m, graftfast.m and shaders.c are built without ARC, graftpt.m with it.
set -eu
cd "$(dirname "$0")/.."
mkdir -p natives native/build
if [ -n "${METALBRIDGE:-}" ]; then
    cp -p "$METALBRIDGE" natives/.metalbridge.new
    mv -f natives/.metalbridge.new natives/metalbridge.dylib
    exit 0
fi
JH="${JAVA_HOME:-$(/usr/libexec/java_home)}"
PATH="$PWD/native/build/cmake-env/bin:$PATH"
export PATH
sh native/shaderdeps.sh
D=native/build/shaderdeps
set -- -arch arm64 -arch x86_64 -mmacosx-version-min=11.0 -O2 \
    -I"$JH/include" -I"$JH/include/darwin" -I"$D/glslang" -I"$D/SPIRV-Cross"
clang "$@" -fobjc-arc -c native/graftpt.m -o native/build/graftpt.o
clang "$@" -fno-objc-arc -dynamiclib -install_name @rpath/metalbridge.dylib \
    -framework Cocoa -framework Metal -framework QuartzCore -weak_framework MetalFX -lc++ \
    -o native/build/metalbridge.dylib native/graft.m native/graftfast.m native/shaders.c native/build/graftpt.o \
    "$D/glslang-build/glslang/libglslang.a" "$D/glslang-build/glslang/libMachineIndependent.a" \
    "$D/glslang-build/glslang/libGenericCodeGen.a" "$D/glslang-build/glslang/OSDependent/Unix/libOSDependent.a" \
    "$D/glslang-build/SPIRV/libSPIRV.a" "$D/glslang-build/glslang/libglslang-default-resource-limits.a" \
    "$D/spvc-build/libspirv-cross-c.a" "$D/spvc-build/libspirv-cross-msl.a" "$D/spvc-build/libspirv-cross-glsl.a" \
    "$D/spvc-build/libspirv-cross-reflect.a" "$D/spvc-build/libspirv-cross-util.a" "$D/spvc-build/libspirv-cross-core.a"
codesign -f -s - --timestamp=none native/build/metalbridge.dylib
mv native/build/metalbridge.dylib natives/metalbridge.dylib
