# Keep JNI bridge entry points invoked by libfedoraflow_profiler.so
-keep class org.fedoraflow.core.profiler.NativeHardwareBridge {
    native <methods>;
}
-keepclasseswithmembernames,includedescriptorclasses class org.fedoraflow.core.profiler.NativeHardwareBridge {
    native <methods>;
}
