# Keep Camera2, OpenGL ES, and Compose classes cleanly

# Phase 2 JNI Bridge classes invoked from liblumapro_native.so
-keep class com.lumapro.camera.camera.NativeRawPipeline { *; }
-keep class com.lumapro.camera.camera.NativeRawPipeline$* { *; }
