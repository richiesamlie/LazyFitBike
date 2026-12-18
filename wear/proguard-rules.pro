# Preserve Wear OS services and activities
-keep class com.fitness.zwiftbike.wear.MainActivity { *; }
-keep class com.fitness.zwiftbike.wear.SensorWorkoutService { *; }
-keep class com.fitness.zwiftbike.wear.WearOtaListenerService { *; }
-keep class com.fitness.zwiftbike.wear.WatchInstallReceiver { *; }
-keep class com.samsung.android.service.health.tracking.** { *; }
-keep class androidx.health.services.** { *; }
-dontwarn com.samsung.android.service.health.tracking.**
-dontwarn org.slf4j.**
