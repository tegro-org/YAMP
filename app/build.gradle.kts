import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.baselineprofile)
    alias(libs.plugins.roborazzi)
}

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localProperties.load(FileInputStream(localPropertiesFile))
}
val defaultSalt = "\"XGRlBW9FXlekgbPrRHuSiA\""
val rawSalt = localProperties.getProperty("YANDEX_SALT")
    ?: System.getenv("YANDEX_SALT")
val yandexSalt = if (rawSalt.isNullOrBlank()) {
    defaultSalt
} else if (rawSalt.startsWith("\"") && rawSalt.endsWith("\"")) {
    rawSalt
} else {
    "\"$rawSalt\""
}

// Sign-in by a code on the phone (devices without WebView) needs the secret of the client the app signs in as.
// It is never kept in the repository: local.properties or the CI secret. Without it the app explains how to enable WebView.
val deviceSecret = (localProperties.getProperty("YANDEX_DEVICE_SECRET") ?: System.getenv("YANDEX_DEVICE_SECRET")).orEmpty()
    .trim().removeSurrounding("\"")

composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("app/compose-stability.conf"))
    // `-PcomposeReports`: recomposition and stability reports in build/compose_reports
    if (project.hasProperty("composeReports")) {
        reportsDestination.set(layout.buildDirectory.dir("compose_reports"))
        metricsDestination.set(layout.buildDirectory.dir("compose_reports"))
    }
}

// Version from git (decision D37), never bumped by hand:
//   on a tag vX.Y.Z            -> versionName "X.Y.Z"                      (release)
//   N commits after that tag   -> versionName "X.Y.Z-dev.N+<sha>"          (debug / untagged)
//   no tag yet                 -> "0.0.0-dev.<commits>+<sha>"; no git at all -> "0.0.0-local"
//   versionCode: see appVersionCode below (not from git).
fun git(vararg args: String): String? = runCatching {
    providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().ifBlank { null }
}.getOrNull()

val gitSha = git("rev-parse", "--short", "HEAD")
val gitCount = git("rev-list", "--count", "HEAD")?.toIntOrNull()
val gitDescribe = git("describe", "--tags", "--match", "v[0-9]*", "--long")
val describeMatch = gitDescribe?.let { Regex("^v(\\d+\\.\\d+\\.\\d+)-(\\d+)-g[0-9a-f]+$").find(it) }
val versionBase = describeMatch?.groupValues?.get(1) ?: "0.0.0"
val versionDistance = describeMatch?.groupValues?.get(2)?.toInt() ?: (gitCount ?: 0)
val appVersionName = when {
    gitSha == null -> "0.0.0-local"
    describeMatch != null && versionDistance == 0 -> versionBase
    else -> "$versionBase-dev.$versionDistance+$gitSha"
}
// The build number (versionCode), D123: one sequence, never derived from git and with no base added.
//   release (and any build without the property): .github/build-number, the latest release's number
//   test builds: scripts/build-apk.sh passes -Pyamp.buildNumber=<N>, its own local counter above that number
val releaseBuildNumber = providers.fileContents(rootProject.layout.projectDirectory.file(".github/build-number")).asText.get().trim().toInt()
val appVersionCode = providers.gradleProperty("yamp.buildNumber").orNull?.toIntOrNull() ?: releaseBuildNumber

android {
    namespace = "org.tegro.yamp"
    compileSdk {
        version = release(37)
    }

    // Every lint warning fails the build: the code base is kept at zero warnings.
    lint {
        warningsAsErrors = true
        abortOnError = true
        lintConfig = file("lint.xml")
    }

    defaultConfig {
        applicationId = "org.tegro.music.yamp"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "YANDEX_SALT", yandexSalt)
        buildConfigField("String", "YANDEX_DEVICE_SECRET", "\"$deviceSecret\"")

        ndk {
            abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64"))
        }
    }

    val keystorePath = localProperties.getProperty("KEYSTORE_FILE") ?: System.getenv("KEYSTORE_FILE") ?: "release.keystore"
    val releaseKeystore = rootProject.file(keystorePath)
    val keystorePassword = localProperties.getProperty("KEYSTORE_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD") ?: ""
    val keyAlias = localProperties.getProperty("KEY_ALIAS") ?: System.getenv("KEY_ALIAS") ?: ""
    val keyPassword = localProperties.getProperty("KEY_PASSWORD") ?: System.getenv("KEY_PASSWORD") ?: ""

    val hasValidSigning = releaseKeystore.exists() &&
        keystorePassword.isNotEmpty() &&
        keyAlias.isNotEmpty() &&
        keyPassword.isNotEmpty()

    signingConfigs {
        create("release") {
            if (hasValidSigning) {
                storeFile = releaseKeystore
                storePassword = keystorePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            // Only a requested release build needs the production keystore; tests and lint run without it (CI)
            val releaseRequested = gradle.startParameter.taskNames.any {
                it.contains("Release", ignoreCase = true) && !it.contains("UnitTest", ignoreCase = true)
            }
            if (!hasValidSigning && releaseRequested) {
                throw GradleException("Cannot build release APK without production keystore! Missing valid release.keystore or signing credentials.")
            }
            signingConfig = if (hasValidSigning) signingConfigs.getByName("release") else null
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = if (hasValidSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }
    // Keep both translations installed so the language picker also works offline from a bundle.
    bundle {
        language { enableSplit = false }
    }
    androidResources {
        noCompress.addAll(listOf("tflite", "mp3"))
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
        // Robolectric screenshot tests render with the app's real resources
        unitTests.isIncludeAndroidResources = true
        // The test JVMs' locale (UTF-8) is set for every module in the root build.gradle.kts
    }
}

// Reference screenshots live in git: ./gradlew recordRoborazziDebug to update, verifyRoborazziDebug to compare
roborazzi {
    outputDir.set(file("src/test/screenshots"))
}

// Room schemas are versioned in git, so each future migration can be checked against the previous schema
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material.icons.extended)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)

    // Retrofit & OkHttp
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp.logging)
    implementation(libs.zxing.core)

    // Media3
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.exoplayer.hls)
    // MetadataRetriever (tags of local files, docs/phase-4d-local-files.md §6): moved here from exoplayer in 1.9
    implementation(libs.media3.inspector)

    // Pure domain module: refs, accounts, queue model, provider interfaces (docs/phase-3-providers.md D71)
    implementation(project(":core:domain"))
    implementation(project(":provider:jellyfin"))
    implementation(project(":provider:local"))

    // Coroutines & Serialization
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Security & Navigation & Image Loading
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.palette.ktx)
    // Installs the bundled Baseline Profile on devices without Play Store (sideloaded APK)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    baselineProfile(project(":baselineprofile"))

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.room.testing)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    // StubExoPlayer: a scripted player for the engine tests (PlayerEngineTest)
    testImplementation(libs.media3.test.utils)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.androidx.glance.appwidget.testing)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.uiautomator)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}