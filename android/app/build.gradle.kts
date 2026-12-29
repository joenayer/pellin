import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Every delivered APK is standalone. The Samsung download omits unrelated
// native libraries; the universal build also supports older phones and emulators.
val deliveryAbi = providers.gradleProperty("flowAbi").orElse("universal").get()
// The product's display name lives in ONE place for every platform: APP_NAME in flow/brand.py.
// Android reads it at build time into the app_name resource (launcher, notifications, accessibility
// service) and BuildConfig.APP_NAME (Brand.NAME) for Kotlin copy. Internal names (package id,
// signing, files, update assets) do not change. -PwrenDisplayName=... overrides it for one build.
val brandFile = rootProject.file("../flow/brand.py")
val appDisplayName = providers.gradleProperty("wrenDisplayName").orElse(providers.provider {
    if (brandFile.isFile) {
        Regex("""(?m)^APP_NAME\s*=\s*"([^"]+)"""").find(brandFile.readText())?.groupValues?.get(1)
            ?: "Pellin"
    } else {
        "Pellin"
    }
}).get()
require(deliveryAbi in setOf("universal", "arm64-v8a")) { "flowAbi must be universal or arm64-v8a" }
val preparePreviewAssets by tasks.registering(Sync::class) {
    from("src/main/assets")
    exclude("models/**")
    into(layout.buildDirectory.dir("generated/previewAssets"))
}

android {
    namespace = "com.flowdictation.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.flowdictation.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 37
        versionName = "2.3.27"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        resValue("string", "app_name", appDisplayName)
        buildConfigField("String", "APP_NAME", "\"$appDisplayName\"")
        ndk {
            abiFilters += if (deliveryAbi == "arm64-v8a") listOf("arm64-v8a")
                else listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
    }

    flavorDimensions += "distribution"

    productFlavors {
        // Direct/GitHub distribution (the default): ships the in-app APK
        // updater (src/github) and its install permission/components.
        create("github") {
            dimension = "distribution"
            isDefault = true
        }
        // Google Play distribution: no updater (src/play stub opens the Play
        // listing instead), no REQUEST_INSTALL_PACKAGES, no install
        // components. Play policy prohibits self-update mechanisms.
        create("play") {
            dimension = "distribution"
        }
    }

    // Download speech models after installation instead of embedding 120+ MB.
    // Keep the small checksum-pinned VAD and dictionary assets available offline.
    sourceSets.getByName("main").assets.setSrcDirs(listOf(layout.buildDirectory.dir("generated/previewAssets")))

    signingConfigs {
        // Private persistent preview key, supplied only to trusted CI builds.
        // Never commit this key or put it in an Actions cache/artifact.
        val previewKeyPath = System.getenv("FLOW_PREVIEW_KEYSTORE_PATH")
        if (!previewKeyPath.isNullOrBlank()) {
            fun requiredPreviewEnv(name: String): String =
                System.getenv(name)?.takeIf { it.isNotBlank() }
                    ?: throw GradleException("Missing preview signing configuration: $name")
            create("preview") {
                storeFile = file(previewKeyPath)
                storePassword = requiredPreviewEnv("FLOW_PREVIEW_STORE_PASSWORD")
                keyAlias = requiredPreviewEnv("FLOW_PREVIEW_KEY_ALIAS")
                keyPassword = requiredPreviewEnv("FLOW_PREVIEW_KEY_PASSWORD")
            }
        }
        // Optional release key: create android/keystore.properties (see
        // README) to sign release builds; without it, assembleRelease
        // still runs but leaves the APK unsigned.
        val keystorePropsFile = rootProject.file("keystore.properties")
        if (keystorePropsFile.exists()) {
            val keystoreProps = Properties().apply {
                FileInputStream(keystorePropsFile).use(::load)
            }
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            val keystorePropsFile = rootProject.file("keystore.properties")
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
            signingConfigs.findByName("preview")?.let { signingConfig = it }
            // Keep existing Flow data intact when testing a new signing key.
            applicationIdSuffix = ".preview"
            resValue("string", "app_name", "$appDisplayName Preview")
        }
    }

    buildFeatures {
        buildConfig = true
        resValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    // sherpa-onnx loads .onnx model files via AssetManager; they must not be
    // compressed in the APK or native loading fails.
    androidResources {
        noCompress.add("onnx")
    }
}

// The sherpa-onnx AAR is NOT on Maven Central. It must be downloaded once via
// scripts/fetch-deps.sh into app/libs/ before building.
// SEED-13 (Round 4): the intake is pinned to the one expected AAR by name.
// Any other .aar/.jar in app/libs/ fails the build, naming the file, so an
// unexpected binary can never be compiled in silently.
val pinnedLibsAar = "sherpa-onnx-1.13.8.aar"
tasks.named("preBuild") {
    dependsOn(preparePreviewAssets)
    doFirst {
        val libsDir = file("libs")
        val binaries = libsDir.listFiles { f -> f.extension == "aar" || f.extension == "jar" }
            ?.map { it.name } ?: emptyList()
        val unexpected = binaries - pinnedLibsAar
        if (unexpected.isNotEmpty()) {
            throw GradleException(
                "Unexpected binary in app/libs/: ${unexpected.joinToString(", ")}. " +
                    "The only pinned library is $pinnedLibsAar; remove the file or pin it deliberately.",
            )
        }
        if (pinnedLibsAar !in binaries) {
            throw GradleException(
                "Missing $pinnedLibsAar in app/libs/. Run ./scripts/fetch-deps.sh " +
                    "from the android/ directory first (see android/README.md).",
            )
        }
    }
}

dependencies {
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // The exclusions app picker's recycled list (2.3.14 picker-speed rebuild);
    // 1.3.2 is the version material 1.12.0 pairs with.
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // Background transcription of long voice notes (battery-friendly constraints).
    // The app lock's system unlock prompt (fingerprint, face, or the
    // phone's screen lock) — androidx.biometric 1.1.0.
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // Streaming official .tar.bz2 speech-model imports; pinned Apache release.
    implementation("org.apache.commons:commons-compress:1.28.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    // SEED-13: explicit pinned intake (was a *.aar/*.jar wildcard fileTree).
    implementation(files("libs/$pinnedLibsAar"))
}
