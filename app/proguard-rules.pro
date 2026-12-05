# Keep Room entities/DAOs
-keep class com.example.data.db.** { *; }
-keepclassmembers class com.example.data.db.** { *; }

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
-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod
-dontwarn kotlinx.**
-keep class kotlinx.** { *; }

# Keep Room
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**

# Keep enum/classes used by reflection
-keepclassmembers enum * { *; }
-dontwarn java.lang.invoke.**
