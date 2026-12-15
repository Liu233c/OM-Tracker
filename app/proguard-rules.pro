# Keep ONNX Runtime Java/JNI classes
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# Keep Android components & reflection (BluetoothGatt.refresh)
-keep class com.liu233.omtracker.MainActivity { *; }
-keep class com.liu233.omtracker.TrackerService { *; }
-keep class com.liu233.omtracker.GimbalKeyAccessibilityService { *; }
-keep class com.liu233.omtracker.NativePreproc { *; }
-keep class com.liu233.omtracker.NcnnVulkanRunner { *; }
-keep class com.liu233.omtracker.MimoNative { *; }
-dontwarn top.yukonga.miuix.**
-dontwarn androidx.navigationevent.**
