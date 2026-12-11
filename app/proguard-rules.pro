-dontwarn io.github.libxposed.**
-dontwarn kotlin.**
-dontwarn org.luckypray.dexkit.**
-adaptresourcefilecontents META-INF/xposed/java_init.list

-keep public class com.wxhelper.lite.WxHelperLiteModule {
    public <init>();
}

-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

-keep,allowshrinking,allowoptimization,allowobfuscation class ** implements io.github.libxposed.api.XposedInterface$Hooker
-keepclassmembers,allowoptimization class ** implements io.github.libxposed.api.XposedInterface$Hooker {
    public *** intercept(io.github.libxposed.api.XposedInterface$Chain);
}

-keepclasseswithmembernames class org.luckypray.dexkit.** {
    native <methods>;
}
-keep class org.luckypray.dexkit.DexKitBridge { *; }
