# Keep JNI bridge called from Rust libp2pecho.so
-keep class com.incognitums.p2pecho.NativeTalkBridge {
    *;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
