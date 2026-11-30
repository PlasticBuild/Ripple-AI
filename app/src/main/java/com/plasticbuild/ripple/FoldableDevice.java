package com.plasticbuild.ripple;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Build;
import java.util.List;

/** Device capability, independent of the visible screen, size, rotation or current posture. */
public final class FoldableDevice {
    private FoldableDevice() {}

    public static boolean supportsDisplayTargeting(Context context) {
        try {
            if (context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_SENSOR_HINGE_ANGLE)) return true;
        } catch (RuntimeException ignored) { /* Try the other public capability sources. */ }
        if (Build.VERSION.SDK_INT >= 30) try {
            SensorManager sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            if (sensors != null && !sensors.getSensorList(Sensor.TYPE_HINGE_ANGLE).isEmpty()) return true;
        } catch (RuntimeException ignored) { /* Some OEMs expose only Window Extensions. */ }
        return supportedWindowFolds(context.getClassLoader());
    }

    private static boolean supportedWindowFolds(ClassLoader loader) {
        // This optional OEM library is a public extension API, not hidden framework state.
        // Its supported fold list is stable even on the cover screen and can contain
        // multiple folds. No listener, angle reading, Activity or permission is needed.
        try {
            Class<?> provider = Class.forName("androidx.window.extensions.WindowExtensionsProvider", false, loader);
            Object extensions = provider.getMethod("getWindowExtensions").invoke(null);
            return supportedFolds(extensions,
                Class.forName("androidx.window.extensions.WindowExtensions", false, loader),
                Class.forName("androidx.window.extensions.layout.WindowLayoutComponent", false, loader),
                Class.forName("androidx.window.extensions.layout.SupportedWindowFeatures", false, loader),
                Class.forName("androidx.window.extensions.layout.DisplayFoldFeature", false, loader));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return false; }
    }

    static boolean supportedFolds(Object extensions, Class<?> extensionsApi, Class<?> layoutApi,
                                  Class<?> supportedApi, Class<?> foldApi) {
        try {
            if (!extensionsApi.isInstance(extensions)) return false;
            Object layout = extensionsApi.getMethod("getWindowLayoutComponent").invoke(extensions);
            if (!layoutApi.isInstance(layout)) return false;
            Object supported = layoutApi.getMethod("getSupportedWindowFeatures").invoke(layout);
            if (!supportedApi.isInstance(supported)) return false;
            Object features = supportedApi.getMethod("getDisplayFoldFeatures").invoke(supported);
            if (!(features instanceof List<?>)) return false;
            for (Object feature : (List<?>) features) if (foldApi.isInstance(feature)) return true;
            return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return false; }
    }
}
