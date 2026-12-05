# Keep data models / Room / reflection-used classes
-keep class com.example.** { *; }
-keepclassmembers class com.example.** { *; }

# Gemini / Google AI SDK
-keep class com.google.ai.** { *; }
-keepclassmembers class com.google.ai.** { *; }
-dontwarn com.google.ai.**

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# Kotlin serialization / coroutines
-keepattributes *Annotation*,InnerClasses,Signature
-dontwarn kotlinx.**
-keep class kotlinx.** { *; }

# Keep Room
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**

# General
-dontwarn java.lang.invoke.**
