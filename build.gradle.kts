buildscript {
    repositories { maven { url = uri("file:///home/hatch/workspace/tools/local-maven") }; google(); mavenCentral() }
    dependencies { classpath("com.android.tools.build:gradle:9.5.3"); classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.2.20") }
}
