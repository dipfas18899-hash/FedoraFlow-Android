# Keep public display bridge and watchdog contracts used by :app and reflection-based X11 launchers
-keep class org.fedoraflow.core.display.GpuAcceleratorConfig { *; }
-keep class org.fedoraflow.core.display.RendererWatchdog { *; }
-keep class org.fedoraflow.core.display.X11DisplayBridge { *; }
