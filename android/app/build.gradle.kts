import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.incognitums.p2pecho"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.incognitums.p2pecho"
        minSdk = 26
        targetSdk = 36
        versionCode = 8
        versionName = "0.5.3"
        resourceConfigurations += listOf("en", "th")

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("foss") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_PLAY_FLAVOR", "false")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "IS_PLAY_FLAVOR", "true")
        }
    }

    dependenciesInfo {
        // Strip Google Play's proprietary encrypted dependency metadata block from APKs/AABs
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += listOf(
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "DebugProbesKt.bin",
                "kotlin/**"
            )
        }
    }

    signingConfigs {
        val keystoreProps = Properties()
        val propsFile = rootProject.file("keystore.properties")
        if (propsFile.isFile) {
            propsFile.inputStream().use { keystoreProps.load(it) }
        }

        val rawStoreFile = System.getenv("P2PECHO_KEYSTORE_PATH")
            ?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("storeFile")?.trim()?.takeIf { it.isNotBlank() }
        val rawStorePassword = System.getenv("P2PECHO_KEYSTORE_PASSWORD")
            ?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("storePassword")?.trim()?.takeIf { it.isNotBlank() }
        val rawKeyAlias = System.getenv("P2PECHO_KEY_ALIAS")
            ?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("keyAlias")?.trim()?.takeIf { it.isNotBlank() }
        val rawKeyPassword = System.getenv("P2PECHO_KEY_PASSWORD")
            ?.takeIf { it.isNotBlank() }
            ?: keystoreProps.getProperty("keyPassword")?.trim()?.takeIf { it.isNotBlank() }

        val resolvedKeystoreFile = rawStoreFile?.let { path ->
            val candidate = File(path)
            if (candidate.isAbsolute) candidate else rootProject.file(path)
        }?.takeIf { it.isFile }

        if (
            resolvedKeystoreFile != null &&
            rawStorePassword != null &&
            rawKeyAlias != null &&
            rawKeyPassword != null
        ) {
            create("release") {
                storeFile = resolvedKeystoreFile
                storePassword = rawStorePassword
                keyAlias = rawKeyAlias
                keyPassword = rawKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.zxing:core:3.5.3")
}
