# CineMonitor Android ProGuard/R8 rules
# Scaffold 阶段 release 未开启 minify；开启后保持 JNI 桥接类与原生回调不被混淆。
-keep class com.dsh.cinemonitor.media.NativeWebRtc { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
