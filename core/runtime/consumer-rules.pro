# Keep runtime metadata serialized via kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keep,includedescriptorclasses class org.fedoraflow.core.runtime.**$$serializer { *; }
-keepclassmembers class org.fedoraflow.core.runtime.** {
    *** Companion;
}
-keepclasseswithmembers class org.fedoraflow.core.runtime.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Apache Commons Compress and Tukaani XZ reflective/optional codecs
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn org.brotli.**
-dontwarn com.github.luben.zstd.**
