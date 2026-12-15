# Keep JNI bridge called from Rust libp2pecho.so
-keep class com.incognitums.p2pecho.NativeTalkBridge {
    *;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep Manifest-registered / reflection-referenced Android components
-keep class com.incognitums.p2pecho.CallForegroundService { *; }
-keep class com.incognitums.p2pecho.BootReceiver { *; }
-keep class com.incognitums.p2pecho.MainActivity { *; }
-keep class com.incognitums.p2pecho.ScanQrActivity { *; }
-keep class com.incognitums.p2pecho.ImageViewerActivity { *; }

-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
