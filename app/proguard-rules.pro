# 保留 kotlinx.serialization、Room、JNI 桥接与服务类
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }

# 数据模型与配置序列化
-keep,includedescriptorclasses class com.multitts.assigner.data.model.**$$serializer { *; }
-keepclassmembers class com.multitts.assigner.data.model.** { *** Companion; }
-keepclasseswithmembers class com.multitts.assigner.data.model.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.multitts.assigner.data.repo.**$$serializer { *; }
-keepclassmembers class com.multitts.assigner.data.repo.** { *** Companion; }
-keepclasseswithmembers class com.multitts.assigner.data.repo.** { kotlinx.serialization.KSerializer serializer(...); }

# 共享 NER 引擎模型数据序列化
-keep,includedescriptorclasses class com.multitts.assigner.engine.**$$serializer { *; }
-keepclassmembers class com.multitts.assigner.engine.** { *** Companion; }
-keepclasseswithmembers class com.multitts.assigner.engine.** { kotlinx.serialization.KSerializer serializer(...); }

# 智能听书代理序列化类
-keep,includedescriptorclasses class com.multitts.assigner.proxy.**$$serializer { *; }
-keepclassmembers class com.multitts.assigner.proxy.** { *** Companion; }
-keepclasseswithmembers class com.multitts.assigner.proxy.** { kotlinx.serialization.KSerializer serializer(...); }

# Room 实体与数据库反射保护
-keep class com.multitts.assigner.data.db.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }

# 本地 JNI 推理挂点、端侧 llama.cpp AAR 与 ONNX Runtime
-keep class com.multitts.assigner.proxy.inference.LlamaNativeBridge { *; }
-keep class dev.ffmpegkit.llama.** { *; }
-keep class ai.onnxruntime.** { *; }

# Shizuku 官方 SDK（保留 ShizukuProvider、AIDL 与 newProcess 反射入口）
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
