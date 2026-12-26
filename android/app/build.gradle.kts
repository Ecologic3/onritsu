import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

/** Reads a CI override from a Gradle property (`-PNAME=value`), or else from the environment. */
fun buildSetting(name: String): String? =
    providers.gradleProperty(name).orElse(providers.environmentVariable(name)).orNull?.takeIf { it.isNotBlank() }

/** Only in builds that bring one, see "Song sources" in docs/ARCHITECTURE.md. */
val songSource = findProject(":song-source")

android {
    namespace = "app.onritsu.android"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = buildSetting("ONRITSU_APPLICATION_ID") ?: "app.onritsu.android"
        minSdk = 26
        targetSdk = 36
        versionCode = buildSetting("ONRITSU_VERSION_CODE")?.toInt() ?: 1
        versionName = buildSetting("ONRITSU_VERSION_NAME") ?: "0.1.0"

        buildConfigField("String", "UPDATES_FROM", "\"${buildSetting("ONRITSU_UPDATES_FROM").orEmpty()}\"")
        buildSetting("ONRITSU_ABIS")?.let { ndk.abiFilters += it.split(',') }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val ksPath = System.getenv("ONRITSU_KEYSTORE_PATH")
        val ksPass = System.getenv("ONRITSU_KEYSTORE_PASSWORD")
        val keyAlias = System.getenv("ONRITSU_KEY_ALIAS")
        val keyPass = System.getenv("ONRITSU_KEY_PASSWORD")
        if (!ksPath.isNullOrBlank() && !ksPass.isNullOrBlank() && !keyAlias.isNullOrBlank() && !keyPass.isNullOrBlank()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = ksPass
                this.keyAlias = keyAlias
                this.keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.testLogging.exceptionFormat = TestExceptionFormat.FULL }
    }

    packaging {
        // Android only runs a program from a real file, and a source of songs may bring one.
        jniLibs.useLegacyPackaging = songSource != null
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// Google checks every version with Android Auto by hand, so the Play Store only gets it when this is set.
androidComponents {
    onVariants { variant ->
        if (variant.buildType == "debug" || buildSetting("ONRITSU_ANDROID_AUTO") == "true") {
            variant.sources.manifests.addStaticManifestFile("src/car/AndroidManifest.xml")
            variant.sources.res?.addStaticSourceDirectory("src/car/res")
        }
        // Not allowed in the Play Store, which updates its apps itself.
        if (buildSetting("ONRITSU_UPDATES_FROM") != null) {
            variant.sources.manifests.addStaticManifestFile("src/updates/AndroidManifest.xml")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":source"))
    songSource?.let { implementation(it) }

    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    // Media3 (ExoPlayer + MediaSession)
    val media3Version = "1.11.2"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")

    // Room local database
    val roomVersion = "2.8.5"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Glance Home Screen Widget
    implementation("androidx.glance:glance-appwidget:1.2.0")
    // Glance asks for an old one that crashes at the start when the storage is full.
    implementation("androidx.work:work-runtime:2.11.2")

    // Networking, Serialization, Coroutines & Image Loading
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.coil-kt:coil-compose:2.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
