# Keep JNI bridge called from Rust libp2ptalk.so
-keep class com.incognitums.p2ptalk.NativeTalkBridge {
    *;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
