# LiteRT-LM 0.18.0 ships no consumer ProGuard rules. Its JNI layer calls Kotlin callbacks by name
# (JniMessageCallback/JniInferenceCallback), constructs BenchmarkInfo and reads config objects
# (SamplerConfig, RepetitionPenaltyConfig, ThinkingConfig, ...) through JNI field/method lookups.
# Keep the whole SDK package unrenamed and unstripped; it is used only in the private :inference worker.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep interface com.google.ai.edge.litertlm.** { *; }
-keepclassmembers class com.google.ai.edge.litertlm.** { native <methods>; }
