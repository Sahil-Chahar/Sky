# Add project specific ProGuard rules here.
# Preserve line numbers for crash diagnostics.
-keepattributes SourceFile,LineNumberTable
-keepattributes Signature,InnerClasses,*Annotation*

# B3: Keep JNI bridge classes, native methods, and callbacks looked up via GetMethodID.
-keep class com.example.engine.LlamaNativeBridge {
    native <methods>;
    *;
}
-keep class com.example.engine.LlamaNativeBridge$LlamaTokenCallback {
    public boolean onToken(byte[]);
}
-keepclassmembers class * implements com.example.engine.LlamaNativeBridge$LlamaTokenCallback {
    public boolean onToken(byte[]);
}
-keep class com.example.engine.CactusNativeBridge {
    native <methods>;
    *;
}

# Keep Room entities/DAOs and database constructors.
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }

# Keep AndroidManifest-referenced components.
-keep class com.example.SkyApplication { *; }
-keep class com.example.MainActivity { *; }
-keep class com.example.assistant.** { *; }
