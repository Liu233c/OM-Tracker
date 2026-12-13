# Keep ONNX Runtime Java/JNI classes
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep Android components & reflection (BluetoothGatt.refresh)
-keep class com.liu233.omtracker.MainActivity { *; }
-keep class com.liu233.omtracker.TrackerService { *; }
-dontwarn top.yukonga.miuix.**
-dontwarn androidx.navigationevent.**
