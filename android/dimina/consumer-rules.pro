# 保留 DiminaServiceBridge 相关类
-keep class com.didi.dimina.core.Bridge {
    *;
}

# TFLite Task Library / support-api / runtime（objdetect dsh-ObjDetect 推理主路）。
# Task 库大量 JNI + 反射访问（TaskJniUtils），R8 裁剪/混淆直接 NoClassDefFoundError
# （2026-12-16 真机 dsh-go 正式包 FATAL 实锤：org.tensorflow.lite.DataType 被裁）。
# Task Library 官方 README 的标准 keep：整包保留，勿混淆。
-keep class org.tensorflow.lite.** { *; }
-keep class com.google.android.odml.image.** { *; }
-dontwarn org.tensorflow.lite.**
-dontwarn com.google.android.odml.**