# ProGuard / R8 rules for VLESS Card VPN (release builds are minified).

# Project classes: small, and some are referenced by name (manifest aliases, enums restored
# from saved JSON via valueOf, JNI callbacks). Keeping them whole is safe; R8 still strips
# unused library code (material-icons-extended etc.), which is where the size is.

# Xray-core (2dust/AndroidLibXrayLite, gomobile): Go calls back into these via JNI.
-keep class libv2ray.** { *; }
-keep interface libv2ray.** { *; }
-keep class go.** { *; }
-keep interface go.** { *; }

# Native methods (hev-socks5-tunnel, byedpi launcher).
-keepclasseswithmembernames class * {
    native <methods>;
}

# OkHttp optional TLS providers that are not on Android.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Readable stack traces in crash reports.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Diagnostic strings (including route names) belong to debug builds only.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}
-keep class com.vlesscardvpn.core.TProxyService { *; }
