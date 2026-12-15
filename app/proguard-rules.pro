-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# kotlinx.serialization (scoped strictly to @Serializable models)
-dontwarn kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.ez.flipperremote.**$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.ez.flipperremote.** {
    *** Companion;
}
-keepclasseswithmembers @kotlinx.serialization.Serializable class com.ez.flipperremote.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable enum com.ez.flipperremote.** { *; }

# Keep Android service / receiver / activity entry points
-keep class com.ez.flipperremote.nfc.FlipperHostApduService { *; }
-keep class com.ez.flipperremote.tile.FlipperRemoteTileService { *; }
-keep class com.ez.flipperremote.widget.QuickIrWidgetProvider { *; }
-keep class com.ez.flipperremote.widget.RemotePadWidgetProvider { *; }
-keep class com.ez.flipperremote.widget.RemotePadWidgetConfigActivity { *; }

# Strip verbose/debug/info logging in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
