# ML Kit / Play services code scanner discovers components via reflection.
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_code_scanner.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode.** { *; }
-keep class com.google.firebase.components.** { *; }

# Local adb: libadb looks up Conscrypt by reflection; BouncyCastle/Conscrypt use JNI and providers.
-keep class io.github.muntashirakon.** { *; }
-keep class org.conscrypt.** { *; }
-keep class org.bouncycastle.** { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**


# Run by app_process as the shell user to start/stop tethering.
-keep class com.github.macsinspace.bleunlockcompanion.TetherMain { public static void main(java.lang.String[]); }
