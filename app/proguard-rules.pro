# 保留 kotlinx.serialization 与 Room 相关类
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.multitts.assigner.data.model.**$$serializer { *; }
-keepclassmembers class com.multitts.assigner.data.model.** { *** Companion; }
-keepclasseswithmembers class com.multitts.assigner.data.model.** { kotlinx.serialization.KSerializer serializer(...); }
