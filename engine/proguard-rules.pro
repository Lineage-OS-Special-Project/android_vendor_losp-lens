# ONNX Runtime and MediaPipe reach their classes and fields from native code and by reflection.
-keep class ai.onnxruntime.** { *; }
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
# MediaPipe's Graph logs through Flogger, which loads its backend (DefaultPlatform) by name: renamed by R8, Graph fails to load.
-keep class com.google.common.flogger.** { *; }
-dontwarn com.google.auto.value.**
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.mediapipe.proto.CalculatorProfileProto$CalculatorProfile
-dontwarn com.google.mediapipe.proto.GraphTemplateProto$CalculatorGraphTemplate
