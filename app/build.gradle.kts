plugins { id("com.android.application") }

android {
    namespace = "inc.fun.joyride"
    compileSdk = 36
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    // Package native libraries unchanged so builds match with or without the NDK.
    packaging.jniLibs.keepDebugSymbols += "**/*.so"
    defaultConfig {
        applicationId = "com.imayx.joyride"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val releaseStore = providers.environmentVariable("SKYDROID_STORE").orNull
    if (releaseStore != null) {
        signingConfigs.create("prototype") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("SKYDROID_PASSWORD").get()
            keyAlias = providers.environmentVariable("SKYDROID_ALIAS").orNull ?: "joyrideayx"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("prototype")
        }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.10.1")
    implementation(files("libs/sherpa-onnx-1.13.8.aar"))
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}

// Offline local-maven me jo lifecycle hai wahi force karo
configurations.all {
    resolutionStrategy {
        force("androidx.lifecycle:lifecycle-viewmodel:2.10.0")
        force("androidx.lifecycle:lifecycle-viewmodel-android:2.10.0")
        force("androidx.lifecycle:lifecycle-livedata-core:2.10.0")
        force("androidx.lifecycle:lifecycle-process:2.10.0")
        force("androidx.lifecycle:lifecycle-runtime-android:2.10.0")
        force("androidx.lifecycle:lifecycle-common:2.10.0")
        force("androidx.lifecycle:lifecycle-common-jvm:2.10.0")
        force("androidx.lifecycle:lifecycle-viewmodel-savedstate-android:2.10.0")
        force("androidx.lifecycle:lifecycle-runtime-ktx-android:2.10.0")
    }
}
tasks.withType<Test>().configureEach { systemProperty("java.net.preferIPv4Stack", "true") }
