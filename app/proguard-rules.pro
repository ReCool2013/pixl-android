# Add project specific ProGuard rules here.

# Keep BLE classes (协议层涉及反射式数据解析)
-keep class com.pixl.manager.ble.** { *; }
-keep class com.pixl.manager.model.** { *; }

# Keep Activity classes (manifest 声明，系统通过反射实例化)
-keep public class com.pixl.manager.** extends android.app.Activity

# Keep util classes (EventBus Listener 接口等)
-keep class com.pixl.manager.util.** { *; }

# Kotlin coroutines
-keepnames class kotlinx.coroutines.internal.MainCoroutineFactory
-dontwarn kotlinx.coroutines.**

# 保留泛型签名与注解（数据解析依赖）
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod

# ViewBinding 生成的类
-keep class com.pixl.manager.databinding.** { *; }
# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in the Android SDK tools.

# Keep BLE classes
-keep class com.pixl.manager.ble.** { *; }
-keep class com.pixl.manager.model.** { *; }

# Kotlin coroutines
-keepnames class kotlinx.coroutines.internal.MainCoroutineFactory
-dontwarn kotlinx.coroutines.**
