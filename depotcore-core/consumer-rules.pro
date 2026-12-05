# Consumer R8/ProGuard keep rules for io.github.depotcore:depotcore-core

# Zstd JNI native callbacks
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**
