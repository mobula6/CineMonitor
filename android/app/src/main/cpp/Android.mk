# ndk-build 入口：libcmcore.so（arm64-v8a，Android 10 / API 29）。
# 用法：在工程根目录执行 ./scripts/build_native.sh
# 产物：app/src/main/jniLibs/arm64-v8a/libcmcore.so（由脚本拷贝）
#
# 媒体工程师落地指引：
# - 新增 C 源文件放到 cpp/media（音视频/WebRTC 编排）、cpp/protocol（Protobuf 编解码）、cpp/render（如需要）
#   并加入下方 LOCAL_SRC_FILES；
# - 第三方静态库（mbedtls/libjuice/libsrtp/usrsctp/opus）由 scripts/build_deps_android.sh 交叉编译到
#   third_party/android-arm64/lib，头文件在 third_party/android-arm64/include；下方按存在性声明为
#   PREBUILT_STATIC_LIBRARY 并加入 LOCAL_STATIC_LIBRARIES（顺序：依赖者在前）；
# - 需要的系统库加到 LOCAL_LDLIBS（如 -laaudio -lOpenSLES -llog -landroid -lm）。
LOCAL_PATH := $(call my-dir)

CM_TP := $(abspath $(LOCAL_PATH)/../../../../third_party/android-arm64)
CM_PREBUILT :=

# ---- 第三方预编译静态库（仅当文件存在时声明） ----
ifneq ($(wildcard $(CM_TP)/lib/libsrtp2.a),)
include $(CLEAR_VARS)
LOCAL_MODULE := cm_srtp2
LOCAL_SRC_FILES := $(CM_TP)/lib/libsrtp2.a
include $(PREBUILT_STATIC_LIBRARY)
CM_PREBUILT += cm_srtp2
endif

ifneq ($(wildcard $(CM_TP)/lib/libusrsctp.a),)
include $(CLEAR_VARS)
LOCAL_MODULE := cm_usrsctp
LOCAL_SRC_FILES := $(CM_TP)/lib/libusrsctp.a
include $(PREBUILT_STATIC_LIBRARY)
CM_PREBUILT += cm_usrsctp
endif

ifneq ($(wildcard $(CM_TP)/lib/libopus.a),)
include $(CLEAR_VARS)
LOCAL_MODULE := cm_opus
LOCAL_SRC_FILES := $(CM_TP)/lib/libopus.a
include $(PREBUILT_STATIC_LIBRARY)
CM_PREBUILT += cm_opus
endif

ifneq ($(wildcard $(CM_TP)/lib/libjuice.a),)
include $(CLEAR_VARS)
LOCAL_MODULE := cm_juice
LOCAL_SRC_FILES := $(CM_TP)/lib/libjuice.a
include $(PREBUILT_STATIC_LIBRARY)
CM_PREBUILT += cm_juice
endif

ifneq ($(wildcard $(CM_TP)/lib/libmbedtls.a),)
include $(CLEAR_VARS)
LOCAL_MODULE := cm_mbedtls
LOCAL_SRC_FILES := $(CM_TP)/lib/libmbedtls.a
include $(PREBUILT_STATIC_LIBRARY)
CM_PREBUILT += cm_mbedtls
endif

ifneq ($(wildcard $(CM_TP)/lib/libmbedx509.a),)
include $(CLEAR_VARS)
LOCAL_MODULE := cm_mbedx509
LOCAL_SRC_FILES := $(CM_TP)/lib/libmbedx509.a
include $(PREBUILT_STATIC_LIBRARY)
CM_PREBUILT += cm_mbedx509
endif

ifneq ($(wildcard $(CM_TP)/lib/libmbedcrypto.a),)
include $(CLEAR_VARS)
LOCAL_MODULE := cm_mbedcrypto
LOCAL_SRC_FILES := $(CM_TP)/lib/libmbedcrypto.a
include $(PREBUILT_STATIC_LIBRARY)
CM_PREBUILT += cm_mbedcrypto
endif

# ---- 主共享库 ----
include $(CLEAR_VARS)

LOCAL_MODULE := cmcore

LOCAL_SRC_FILES := \
    protocol/CMProtobufCodec.c \
    media/CMRTPDepacketizer.c \
    media/cm_sdp.c \
    media/cm_audio.c \
    media/cm_webrtc_engine.c \
    media/cm_jni.c

LOCAL_C_INCLUDES := \
    $(LOCAL_PATH)/protocol \
    $(LOCAL_PATH)/media \
    $(LOCAL_PATH)/render \
    $(CM_TP)/include

LOCAL_CFLAGS := -std=c99 -O2 -Wall -Wextra -Wno-unused-parameter
LOCAL_STATIC_LIBRARIES := $(CM_PREBUILT)
LOCAL_LDFLAGS += -Wl,--gc-sections -Wl,--exclude-libs,ALL \
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
LOCAL_LDLIBS := -llog -laaudio -lm

include $(BUILD_SHARED_LIBRARY)
