# Serializable bridge protocol payloads kept by kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keep,includedescriptorclasses class org.fedoraflow.core.bridges.**$$serializer { *; }
-keepclassmembers class org.fedoraflow.core.bridges.** {
    *** Companion;
}
-keepclasseswithmembers class org.fedoraflow.core.bridges.** {
    kotlinx.serialization.KSerializer serializer(...);
}
