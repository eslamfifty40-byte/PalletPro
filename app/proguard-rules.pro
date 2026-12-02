# PALLET PRO — R8/ProGuard rules.
# The app is a single small module using programmatic UI + org.json models;
# keep the app package intact so manifest components, the JobService and
# name-based resource lookups keep working after obfuscation settings apply.
-keep class com.palletpro.app.** { *; }
-keepclassmembers class com.palletpro.app.** { *; }
# org.json ships with the Android framework; nothing to keep or warn about.
