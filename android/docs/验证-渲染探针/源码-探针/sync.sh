#!/bin/bash
# 将主工程 render 测试同步到真机探针工程（不改动主工程）
set -e
SRC="$(cd "$(dirname "$0")/../../.." && pwd)"
P="/tmp/cm_render_probe"
cp "$SRC/app/src/main/java/com/dsh/cinemonitor/media/MediaTypes.kt" "$P/app/src/main/java/com/dsh/cinemonitor/media/"
rm -f "$P"/app/src/main/java/com/dsh/cinemonitor/render/*.kt
cp "$SRC"/app/src/main/java/com/dsh/cinemonitor/render/*.kt "$P/app/src/main/java/com/dsh/cinemonitor/render/"
rm -f "$P"/app/src/test/java/com/dsh/cinemonitor/render/*.kt
cp "$SRC"/app/src/test/java/com/dsh/cinemonitor/render/*.kt "$P/app/src/test/java/com/dsh/cinemonitor/render/"
echo synced
