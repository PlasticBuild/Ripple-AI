# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.

# R8 handles Compose optimization automatically. 
# Broadly keeping all compose classes prevents maximum shrinking.
# We only keep what's strictly necessary if we encounter issues.

# Keep WebView JavaScript interfaces - essential for functionality
# ONNX Runtime resolves these Java classes/members through JNI. Its Android AAR
# has no consumer rules: https://onnxruntime.ai/docs/build/android.html
-keep class ai.onnxruntime.** { *; }

-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# PDFBox-Android 2.0.27.0 references optional JP2Android codecs, which were never
# bundled in Ripple. Its JPX reader checks for the decoder and reports the missing
# codec. Keep that existing limitation; suppress only these two optional types.
# https://github.com/TomRoush/PdfBox-Android#optional-dependencies
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.gemalto.jp2.JP2Encoder

# Keep the data classes for GSON but allow obfuscation of names
# Since we added @SerializedName, we don't need to keep the field names.
-keepclassmembers class com.plasticbuild.ripple.data.** {
    <fields>;
}

# Keep Enums for GSON serialization
-keepclassmembers enum com.plasticbuild.ripple.data.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Preserve line number information for debugging (optional, remove for absolute min size)
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Offline speech uses these exact JNI names; leave the rest of the speech UI shrinkable.
-keep class com.plasticbuild.ripple.WhisperNative { native <methods>; }

# Optimization flags
-optimizationpasses 5
-dontusemixedcaseclassnames
-dontskipnonpubliclibraryclasses

# Remove log messages in release builds (improves performance and size)
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** v(...);
    public static *** i(...);
}

# Gecko runtime.yaml uses SnakeYAML classes whose logger initializers call
# Class.getPackage().getName(). Keep nonempty packages while allowing class and
# member renaming, shrinking, and optimization.
-keeppackagenames org.yaml.snakeyaml,org.yaml.snakeyaml.**

# Firebase component discovery constructs manifest-listed registrars reflectively
# with Class.getDeclaredConstructor().newInstance(). Its dependency consumer rule
# keeps implementing classes but R8 removed their public no-arg constructors in
# the signed Build59 artifact, leaving ML Kit's SharedPrefManager unregistered.
# Retain only that reflective constructor boundary; other ML Kit code stays
# shrinkable/optimizable. This file is shared by release and optimized-debug.
-keepclassmembers class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}
