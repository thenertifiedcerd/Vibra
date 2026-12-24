# Consumer R8/ProGuard rules for com.audiohaptics
# Automatically merged into any app consuming this AAR via AGP.

# Preserve Kotlin metadata so reflection, default parameters, and top-level functions remain intact.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class kotlin.Metadata { *; }

# Keep the public library API surface intact for Kotlin/Java consumers.
-keep public class com.audiohaptics.** {
    public protected *;
}

# Keep enum values()/valueOf() for serialization and HapticTimelineParser lookups.
-keepclassmembers enum com.audiohaptics.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Preserve Android Visualizer / Vibrator callback overrides invoked by the framework.
-keepclassmembers class com.audiohaptics.LiveVisualizerCapture$* implements android.media.audiofx.Visualizer$OnDataCaptureListener {
    public void onWaveFormDataCapture(...);
    public void onFftDataCapture(...);
}
