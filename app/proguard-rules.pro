# 保留注解与泛型签名（Compose / CameraX 需要）
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes SourceFile,LineNumberTable

# 语音识别相关类若通过反射访问，保留
-keep class com.example.teleprompter.recognition.** { *; }
