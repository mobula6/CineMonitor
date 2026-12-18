# ndk-build 应用配置：仅 arm64-v8a，API 29（目标真机 Huawei MatePad 10.4 / Android 10）。
APP_ABI := arm64-v8a
APP_PLATFORM := android-29
APP_OPTIM := release
APP_STL := none
APP_CFLAGS := -std=c99 -O2 -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter
