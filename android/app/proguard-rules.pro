# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
# ===== 2026-12-15 验证床:release+R8 等价 dsh-go 生产形态(dshgo-slim keep 规则同构) =====
# Dimina 容器全 keep:SDK 源码依赖,容器 wire 层/扩展模块经字符串注册,混淆即崩
-keep class com.didi.dimina.** { *; }
# ML Kit 组件注册类经 manifest meta-data 字符串反射加载,混淆改名即 MlKitContext not initialized
-keep class com.google.mlkit.** { *; }
-keep class com.google.firebase.components.** { *; }
-keep class com.google.firebase.** { *; }
