# ErrorProne 2.30.0's CLASS-retained modifier annotations reference this JDK
# compiler enum. Android has no compiler model; it is not needed at runtime.
# Apply this exception only when shrinking the optimized instrumentation APK.
-dontwarn javax.lang.model.element.Modifier
