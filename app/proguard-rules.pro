# JNI entry points of the native DSP library are looked up by name.
-keep class org.openosc.core.dsp.NativeDsp { *; }
-keepclasseswithmembernames class * { native <methods>; }
