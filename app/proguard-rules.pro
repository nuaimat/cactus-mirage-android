# JNI bridge: native methods and the engine wrapper class must keep their names.
-keepclasseswithmembernames class * { native <methods>; }
-keep class com.nuaimat.cactus_mirage_live.CactusEngine { *; }