# ============================================================================
# LocalMic (org.localmic.app) — R8 Full Mode Release Rules
# ============================================================================

# 1. Stacktrace Hygiene (Readable release crash logs without leaking host paths)
-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable

# 2. R8 Full Mode Metadata, Generics & Coroutines Safety
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault
-keep class kotlin.Metadata { *; }
-keep class kotlin.coroutines.Continuation

# 3. sherpa-onnx JNI Bridge & Native Config Classes (CRITICAL)
# libsherpa-onnx-jni.so reflects over package/class/field names directly from C++.
# Obfuscating or shrinking any class/field here triggers fatal JNI NoSuchFieldError.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep interface com.k2fsa.sherpa.onnx.** { *; }

# Preserve all native JNI entrypoints and their parameter/return descriptor types
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 4. kotlinx.serialization — Outbound Payloads (localmic.capture.v1) & Room JSON
# Keep @Serializable classes in LocalMic's namespace so write-only webhook fields
# and generic collection payloads are never pruned by R8 Full Mode.
-keep @kotlinx.serialization.Serializable class org.localmic.app.** { *; }

-if @kotlinx.serialization.Serializable class org.localmic.app.**
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}

-if @kotlinx.serialization.Serializable class org.localmic.app.** {
    static **$* *;
}
-keepnames class <2>$<3>

-keepclassmembers class org.localmic.app.**$$serializer {
    *;
}

# 5. WorkManager Background Workers (EcoDrain, OutboxDispatch, AudioRetention)
# Preserve (Context, WorkerParameters) constructors instantiated reflectively
-keepclassmembers class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# 6. Enum safety for Room TypeConverters & State Machine persistence
-keepclassmembers enum org.localmic.app.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
