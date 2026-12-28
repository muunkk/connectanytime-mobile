import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// The version both apps ship with (MARKETING_VERSION, CURRENT_PROJECT_VERSION), shared with
// iOS; see docs/releasing.md.
val sharedVersion = rootProject.file("../version.xcconfig").readLines()
    .map { it.substringBefore("//").trim() }.filter { "=" in it }
    .associate { it.substringBefore("=").trim() to it.substringAfter("=").trim() }
val signingProperties = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
val validateReleaseSigning = tasks.register("validateReleaseSigning") {
    doLast {
        val required = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
        check(required.all { !signingProperties.getProperty(it).isNullOrBlank() }) {
            "Release signing requires keystore.properties with storeFile, storePassword, keyAlias and keyPassword. See keystore.properties.example."
        }
        check(rootProject.file(signingProperties.getProperty("storeFile")).isFile) { "Release keystore storeFile does not exist." }
    }
}
tasks.configureEach { if (name == "preReleaseBuild") dependsOn(validateReleaseSigning) }
android {
    namespace = "com.muunkk.connectanytime"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "27.1.12297006"
    defaultConfig {
        applicationId = "com.muunkk.connectanytime"
        minSdk = 29
        targetSdk = 36
        versionCode = sharedVersion.getValue("CURRENT_PROJECT_VERSION").toInt()
        versionName = sharedVersion.getValue("MARKETING_VERSION")
        buildConfigField("String", "BUILD_DESCRIPTION", "\"ConnectAnytime Android $versionName (build $versionCode)\"")
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild { cmake { arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON" } }
    }
    signingConfigs {
        create("localRelease") {
            signingProperties.getProperty("storeFile")?.let { storeFile = rootProject.file(it) }
            storePassword = signingProperties.getProperty("storePassword")
            keyAlias = signingProperties.getProperty("keyAlias")
            keyPassword = signingProperties.getProperty("keyPassword")
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("localRelease")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    lint { abortOnError = true }
}
dependencies {
    // Compose 1.11.4: the newest stable Compose that still supports AGP 8.13 and compileSdk 36.
    // BOM 2026.08.00 and later (Compose 1.12) require AGP 9.1 and compileSdk 37.
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    // Material 3 Expressive (MaterialExpressiveTheme, LoadingIndicator, MaterialShapes,
    // ButtonShapes, SegmentedListItem, flexible app bars) is not in material3 1.4.0, which
    // the BOM maps to. 1.5.0-alpha18 is the last release built on Compose 1.11; every later
    // 1.5.0 build (alpha19 to rc01) also needs AGP 9.1 and compileSdk 37. Pinned exactly.
    implementation("androidx.compose.material3:material3:1.5.0-alpha18")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.core:core-splashscreen:1.0.1")
    // The home screen widget (ConnectWidget.kt). Glance 1.2.0 is the newest stable release.
    implementation("androidx.glance:glance-appwidget:1.2.0")
    implementation("androidx.glance:glance-material3:1.2.0")
    testImplementation("androidx.glance:glance-appwidget-testing:1.2.0")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("org.mozilla:rhino:1.7.15")
    testImplementation("androidx.work:work-runtime:2.7.1")
    testImplementation("junit:junit:4.13.2")
}
