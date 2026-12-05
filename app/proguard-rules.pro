# Amphora Steam Plugin APK ProGuard/R8 rules.
# Steam SDK rules (JavaSteam, Protobuf, Zstd, BouncyCastle, OkHttp) are inherited automatically
# from :steam-sdk's consumer-rules.pro.

# Amphora Plugin Protocol v1.0 AIDL Parcelables & Binder stubs
-keep class build.amphora.plugin.** { *; }
