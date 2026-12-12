# ML Kit / Play services code scanner discovers components via reflection.
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_code_scanner.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode.** { *; }
-keep class com.google.firebase.components.** { *; }


# Run by app_process as the shell user to start/stop tethering.
-keep class com.github.macsinspace.bleunlockcompanion.TetherMain { public static void main(java.lang.String[]); }
