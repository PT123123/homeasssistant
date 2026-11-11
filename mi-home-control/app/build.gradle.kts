import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mihome.console"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mihome.console"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "0.10.0"
    }

    // go2rtc 以 libgo2rtc.so 名义打包成 ELF 可执行文件。
    // 必须真实解压到 nativeLibraryDir，Android 10+ 才允许 exec 自身 native 库。
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // 仅测试用，不进 APK：验证小米云签名算法与参考实现一致
    testImplementation(kotlin("test"))
}
