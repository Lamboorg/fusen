plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val versionNameProp = providers.gradleProperty("appVersionName").get()
val versionCodeProp = providers.gradleProperty("appVersionCode").get().toInt()
// GitHub passes missing secrets as empty strings, so blank counts as unset.
fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

android {
    namespace = "com.lamboorg.stickycards"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lamboorg.stickycards"
        minSdk = 26
        targetSdk = 35
        versionCode = versionCodeProp
        versionName = versionNameProp
        buildConfigField("String", "GITHUB_REPO", "\"Lamboorg/fusen\"")
    }

    signingConfigs {
        // CI uses repository secrets when they exist; otherwise the dev key in signing/ (same as Lamboorg Calendar).
        create("release") {
            val ksFile = env("LAMBOORG_KEYSTORE_FILE")
            if (ksFile != null) {
                storeFile = file(ksFile)
                storePassword = env("LAMBOORG_KEYSTORE_PASSWORD")
                keyAlias = env("LAMBOORG_KEY_ALIAS")
                keyPassword = env("LAMBOORG_KEY_PASSWORD")
            } else {
                storeFile = rootProject.file("signing/lamboorg-dev.jks")
                storePassword = "lamboorg-dev"
                keyAlias = "lamboorg"
                keyPassword = "lamboorg-dev"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Release builds carry all the audio (tools/audio/bundle.py writes bundled-audio/ in CI): one stored,
    // uncompressed audio.bin that the app plays slices of straight from the APK.
    // (Google Play's 200 MB base limit will need this moved into an install-time asset pack.)
    sourceSets.getByName("release").assets.srcDir(rootProject.file("bundled-audio"))
    androidResources {
        noCompress += "bin"
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/*.kotlin_module")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.maxHeapSize = "3g" }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    // Robolectric: boots the real app on the JVM in CI and taps through it
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
}
