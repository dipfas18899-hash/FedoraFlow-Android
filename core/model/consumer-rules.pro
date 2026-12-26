# Shared immutable models kept by kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class org.fedoraflow.core.model.**$$serializer { *; }
-keepclassmembers class org.fedoraflow.core.model.** {
    *** Companion;
}
-keepclasseswithmembers class org.fedoraflow.core.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
