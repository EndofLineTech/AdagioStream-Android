import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

val localProps = rootProject.file("local.properties").takeIf { it.exists() }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

android {
    namespace = "com.adagiostream.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.adagiostream.android"
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 158
        versionName = "1.0(158)"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        create("release") {
            storeFile = (System.getenv("KEYSTORE_FILE") ?: localProps?.getProperty("release.storeFile"))?.let { file(it) }
            storePassword = System.getenv("KEYSTORE_PASSWORD") ?: localProps?.getProperty("release.storePassword") ?: ""
            keyAlias = System.getenv("KEY_ALIAS") ?: localProps?.getProperty("release.keyAlias") ?: ""
            keyPassword = System.getenv("KEY_PASSWORD") ?: localProps?.getProperty("release.keyPassword") ?: ""
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            ndk {
                debugSymbolLevel = "FULL"
            }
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
        unitTests {
            isIncludeAndroidResources = true
        }
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Room schema export — keeps the navidrome_cache.db schema under version control
// so future migrations are diffable. v1 is the first exported schema (E6).
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

base {
    val safeVersion = android.defaultConfig.versionName
        ?.replace("(", "-")?.replace(")", "") ?: "unknown"
    archivesName = "AdagioStream-$safeVersion"
}

// beads_adagio-j1g: Gradle (cached + retried) downloads Robolectric's android-all jar; Robolectric
// then runs offline against it instead of doing its own un-retried Maven fetch at test time.
val robolectricRuntime by configurations.creating
val robolectricJarDir = layout.buildDirectory.dir("robolectric-jars").get().asFile
val syncRobolectricJars by tasks.registering(Sync::class) {
    from(robolectricRuntime)
    into(robolectricJarDir)
}
tasks.withType<Test>().configureEach {
    // Input (not just dependsOn) so a pin bump re-runs tests instead of reporting UP-TO-DATE.
    inputs.files(syncRobolectricJars).withPropertyName("robolectricJars").withNormalizer(ClasspathNormalizer::class.java)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricJarDir.path)
    // beads_adagio-nii8: every test class runs in one forked JVM, whose heap defaults to 512m (org.gradle.jvmargs
    // sizes the daemon, not this JVM). With the Robolectric classes it keeps ~360m live after a full GC, so the
    // suite ran at the edge and hit OutOfMemoryError on CI.
    maxHeapSize = "2g"
}

dependencies {
    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // AndroidX
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.appcompat)
    implementation(libs.activity.compose)
    // Chrome Custom Tabs for the Audiobookshelf OIDC/SSO browser step (59p.1.2)
    implementation(libs.browser)
    implementation(libs.navigation.compose)

    // Media3
    implementation(libs.media3.session)
    implementation(libs.media3.common)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // Room — Navidrome music-library cache + download index (E6)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // WorkManager — background offline downloads (E6)
    implementation(libs.work.runtime.ktx)

    // libVLC
    implementation(libs.libvlc.all)

    // Chromecast
    implementation(libs.cast.framework)
    implementation(libs.mediarouter)

    // Coil
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // OkHttp
    implementation(libs.okhttp)

    // Kotlin Serialization
    implementation(libs.kotlinx.serialization.json)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Reorderable
    implementation(libs.reorderable)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    robolectricRuntime(libs.robolectric.android.all)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.room.testing)
    // Robolectric Compose tests of the share-in screen and the Add to Playlist sheet (b9s8).
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.espresso.core)
}
