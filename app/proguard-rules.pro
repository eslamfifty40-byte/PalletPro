# PALLET PRO — R8/ProGuard rules.
# v1.0.7 security audit: the previous blanket
#   -keep class com.palletpro.app.** { *; }
# disabled obfuscation for the ENTIRE app package (every class and member
# kept its real name in the shipped APK). It is removed: the app now gets
# real R8 obfuscation like any production build.
#
# Why this is safe here:
# - Manifest components (MainActivity, SyncJobService) are kept BY NAME
#   automatically by AGP's generated AAPT rules — only their names and
#   required constructors; their methods/fields are still obfuscated.
# - Drawables referenced by NAME via getIdentifier() (founder, pallet1-4)
#   are protected from resource shrinking by res/raw/keep.xml.
# - No reflection, no Class.forName, no JNI, no serialization-by-name:
#   all models are org.json objects built with explicit string keys, and
#   every code reference is a direct call R8 can trace.
# - org.json ships with the Android framework; nothing to keep or warn about.
