# Consumer R8/ProGuard keep rules for io.github.depotcore:steam-sdk

# JavaSteam reflection (handlers, RPC services, callbacks, binary serializables)
-keep class in.dragonbra.javasteam.** { *; }
-dontwarn in.dragonbra.javasteam.**

# Protobuf generated messages accessed reflectively by JavaSteam RPC services
-keep class * extends com.google.protobuf.GeneratedMessage { *; }
-keep class * extends com.google.protobuf.GeneratedMessage$Builder { *; }
-dontwarn com.google.protobuf.**

# Ktor CIO / WebSockets used by JavaSteam CM client
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn org.codehaus.mojo.animal_sniffer.**

# Zstd JNI native callbacks
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**

# BouncyCastle JCA providers registered dynamically by class name
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-dontwarn org.bouncycastle.**

# OkHttp / Okio optional platform classes on Android
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn java.lang.invoke.MethodHandle
-dontwarn javax.naming.**
-dontwarn java.awt.**
-dontwarn javax.swing.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
