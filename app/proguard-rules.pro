# Keep this file narrow. Android manifest components are kept by the Android
# Gradle Plugin, and the app calls its Kotlin Serialization serializers
# directly, so package-wide keep rules would only reduce R8 optimization.

# 看片版插件的脚本引擎 Rhino：按名字反射加载自己的类（正则、内置对象），整包保留
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**
