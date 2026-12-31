# Release shrinking and optimization for VehicleWatch.

-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# kotlinx.serialization: gateway DTOs, generated serializers, and stored enum names.
-keep,allowobfuscation,allowshrinking @kotlinx.serialization.Serializable class dev.vehiclewatch.wear.** { *; }
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    static ** Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class ** {
    static ** INSTANCE;
}
-keepclassmembers class <1> {
    static ** INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers,allowobfuscation class dev.vehiclewatch.wear.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class **$$serializer {
    private ** descriptor;
}
-keepclassmembers enum dev.vehiclewatch.wear.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
    **[] $VALUES;
}

# HTTP: OkHttp and Okio. Keep optional TLS provider lookups working; Ktor is not a direct
# dependency, but its bundled service-loader engines remain available if it is pulled in.
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
-keep class okhttp3.** extends okhttp3.internal.platform.Platform
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.**
-keep,allowobfuscation class * implements io.ktor.client.engine.HttpClientEngineContainer {
    <init>();
}
-keep class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keep class kotlinx.coroutines.CoroutineExceptionHandler { *; }

# Wear OS tiles and watch-face complications are instantiated by the system from the manifest.
-keep class dev.vehiclewatch.wear.glance.VehicleWatchTileService {
    public <init>();
}
-keep class dev.vehiclewatch.wear.glance.VehicleWatchComplicationService {
    public <init>();
}
-keep class * extends androidx.wear.tiles.TileService {
    public <init>();
}
-keep class * extends androidx.wear.watchface.complications.datasource.ComplicationDataSourceService {
    public <init>();
}
-keep class * extends androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService {
    public <init>();
}
# Tile and protolayout protobuf messages can be accessed reflectively by generated code.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}

# Compose: the Compose compiler and libraries bundle consumer rules that preserve
# composables, saved-state restoration, and navigation. Avoid broad keeps so R8 can optimize UI.
-keep,allowobfuscation,allowshrinking class * implements androidx.compose.runtime.saveable.Saver

# Operational logging: VehicleWatchLog and the startup timing line use android.util.Log.i and
# must stay in release builds so field issues can be diagnosed from logcat. Never add an
# -assumenosideeffects rule for android.util.Log here. scripts/check-release-logs.sh verifies
# the release APK still contains these logs.
