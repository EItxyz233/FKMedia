# Xposed 入口由 java_init.list 反射加载，必须保留类名
-keep class fkmedia.coloros.XposedEntry { *; }
-keep class fkmedia.coloros.** { *; }

# libxposed API 由框架提供，不打进 APK
-dontwarn io.github.libxposed.**

# COUI / Compose 自带 consumer rules；这里只保留反射相关的
-dontwarn io.github.suqi8.coui.**
