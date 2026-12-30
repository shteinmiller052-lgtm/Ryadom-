plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
}

// Эмулятор проверяет ту же сборку, что получают люди: отличаются только подпись и процессор.
val forEmulator = System.getenv("RYADOM_EMULATOR") != null

fun secret(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

android {
    namespace = "app.ryadom"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "app.ryadom"
        minSdk = 26
        targetSdk = 36
        versionCode = secret("RYADOM_BUILD")?.toInt() ?: 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Один и тот же ключ для всех сборок: иначе обновление не установится поверх старой версии.
    val keystore = secret("RYADOM_KEYSTORE")
    signingConfigs {
        if (keystore != null) create("family") {
            storeFile = file(keystore)
            storePassword = secret("RYADOM_KEYSTORE_PASSWORD")
            keyAlias = "ryadom"
            keyPassword = secret("RYADOM_KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        release {
            signingConfig = if (forEmulator) signingConfigs.getByName("debug") else signingConfigs.findByName("family")
            ndk { abiFilters += if (forEmulator) listOf("x86_64") else listOf("arm64-v8a", "armeabi-v7a") }
        }
        debug {
            applicationIdSuffix = ".debug"
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
    }
    // Стикеры и живые эмодзи: одна папка на iPhone и Android.
    sourceSets.getByName("main").assets.srcDir("../../stickers")
    testBuildType = "release"
    packaging {
        // Библиотеки сжаты внутри APK: файл проще переслать родным.
        jniLibs.useLegacyPackaging = true
        resources.excludes += listOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint { checkReleaseBuilds = false }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.matrix)
    implementation(libs.webrtc)
    implementation(libs.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.backdrop)
    implementation(libs.lottie)
    implementation(libs.biometric)
    implementation(libs.fragment)
    implementation(libs.core.telecom)
    implementation(libs.zxing)
    implementation(libs.media3.transformer)
    implementation(libs.media3.effect)
    implementation(libs.media3.exoplayer)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
    androidTestImplementation(libs.test.uiautomator)
}
