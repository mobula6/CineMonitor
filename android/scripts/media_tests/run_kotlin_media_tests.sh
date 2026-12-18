#!/bin/bash
# 独立编译并运行 media 包 JVM 单测（不依赖其它并行模块，使用 Gradle 缓存中的 kotlinc/junit）。
# 正式校验仍以 `./gradlew --offline :app:testDebugUnitTest --tests "com.dsh.cinemonitor.media.*"` 为准。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CACHE="$HOME/.gradle/caches/modules-2/files-2.1"
KC="$CACHE/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.1.21/70a69b95905e33806fbee6c6c9c48e2b2b2b4da4/kotlin-compiler-embeddable-2.1.21.jar"
STD="$CACHE/org.jetbrains.kotlin/kotlin-stdlib/2.1.21/97a0975aa19d925e109537af60eb46902920015c/kotlin-stdlib-2.1.21.jar"
JUNIT="$CACHE/junit/junit/4.13.2/8ac9e16d933b6fb43bc7f576336b8f4d7eb5ba12/junit-4.13.2.jar"
HAM="$CACHE/org.hamcrest/hamcrest-core/1.3/42a25dc3219429f0e5d060061f71acb49bf010a0/hamcrest-core-1.3.jar"
ANN="$CACHE/org.jetbrains/annotations/23.0.0/8cc20c07506ec18e0834947b84a864bfc094484e/annotations-23.0.0.jar"
COR="$CACHE/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.10.2/4a9f78ef49483748e2c129f3d124b8fa249dafbf/kotlinx-coroutines-core-jvm-1.10.2.jar"
TROVE="$CACHE/org.jetbrains.intellij.deps/trove4j/1.0.20200330/3afb14d5f9ceb459d724e907a21145e8ff394f02/trove4j-1.0.20200330.jar"
ANDROID="${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
OUT="$ROOT/build/media_tests/kotlin_classes"
rm -rf "$OUT"; mkdir -p "$OUT"
java -cp "$KC:$STD:$COR:$TROVE:$ANN" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
  -classpath "$STD:$ANDROID:$JUNIT:$HAM:$ANN" -d "$OUT" \
  "$ROOT/app/src/main/java/com/dsh/cinemonitor/protocol/WebRtcTransport.kt" \
  "$ROOT"/app/src/main/java/com/dsh/cinemonitor/media/*.kt \
  "$ROOT"/app/src/test/java/com/dsh/cinemonitor/media/*.kt
java -cp "$OUT:$STD:$JUNIT:$HAM:$COR:$ANDROID" org.junit.runner.JUnitCore com.dsh.cinemonitor.media.MediaLogicTest
