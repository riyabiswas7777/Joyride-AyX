# The WebRTC AAR ships without consumer rules. Its native library looks up
# these callbacks, their declaring classes and their parameter types by name.
-keepclasseswithmembers,includedescriptorclasses class org.webrtc.** {
    @org.webrtc.CalledByNative *;
}
-keepclasseswithmembers,includedescriptorclasses class org.jni_zero.** {
    @org.jni_zero.CalledByNative *;
}

# sherpa-onnx JNI looks up OfflineTtsConfig fields by name from native code.
# R8 obfuscation renamed them -> SIGABRT "fid == null GetObjectField" in
# OfflineTts.newFromFile on the phone. Keep the whole package untouched.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclassmembers class com.k2fsa.sherpa.onnx.** { *; }
# Voice model tar.bz2 extraction.
-keep class org.apache.commons.compress.** { *; }
# commons-compress optional deps (asm/xz) app me nahi hain — R8 missing class
# par minifyReleaseWithR8 fail karta tha. Sirf warning band, keep upar wala hai.
-dontwarn org.apache.commons.compress.**
-dontwarn org.objectweb.asm.**
-dontwarn org.tukaani.xz.**
