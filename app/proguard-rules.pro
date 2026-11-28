# JNI looks these up by name.
-keep class com.example.stemdj.NativeBridge { *; }
-keep interface com.example.stemdj.ProgressListener { *; }
-keepclassmembers class * implements com.example.stemdj.ProgressListener { void onProgress(float); }
