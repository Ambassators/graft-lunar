#!/bin/sh
# Mock-based logic test of the patched classes inside the built jar. The mock dev.graft.legacy.Objc is first on the
# classpath, so libgraft.dylib is never loaded and no Metal call is made.
cd "$(dirname "$0")"
rm -rf classes && mkdir classes
javac -nowarn -XDignore.symbol.file -cp "../graft-1.8.9-1.1.1-lunar.jar:/Users/amb/.gradle/caches/modules-2/files-2.1/org.lwjgl.lwjgl/lwjgl/2.9.4-nightly-20150209/697517568c68e78ae0b4544145af031c81082dfe/lwjgl-2.9.4-nightly-20150209.jar:/Users/amb/.gradle/caches/modules-2/files-2.1/org.apache.logging.log4j/log4j-api/2.0-beta9/1dd66e68cccd907880229f9e2de1314bd13ff785/log4j-api-2.0-beta9.jar" -d classes $(find mock src -name '*.java') 2>&1 | grep -E 'error' -A3
java --add-opens java.base/java.nio=ALL-UNNAMED -cp "classes:../graft-1.8.9-1.1.1-lunar.jar:/Users/amb/.gradle/caches/modules-2/files-2.1/org.lwjgl.lwjgl/lwjgl/2.9.4-nightly-20150209/697517568c68e78ae0b4544145af031c81082dfe/lwjgl-2.9.4-nightly-20150209.jar:/Users/amb/.gradle/caches/modules-2/files-2.1/org.apache.logging.log4j/log4j-api/2.0-beta9/1dd66e68cccd907880229f9e2de1314bd13ff785/log4j-api-2.0-beta9.jar" dev.graft.legacy.LunarCompatTest 2>&1 | tail -2
