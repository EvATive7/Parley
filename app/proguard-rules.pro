# Add project specific ProGuard rules here.

# Element's prebuilt JNI exports bind to the published OggOpusEncoderImpl class and method names.
-keep class io.element.android.opusencoder.** { *; }

# ML Kit discovers its components reflectively via MlKitInitProvider; without the no-arg
# constructors, language ID silently never registers in minified builds.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
