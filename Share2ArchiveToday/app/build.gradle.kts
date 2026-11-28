plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

android {
    namespace = "org.gnosco.share2archivetoday"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.gnosco.share2archivetoday"
        minSdk = 23
        targetSdk = 37
        versionCode = 61
        versionName = "6.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "distribution"
    productFlavors {
        // Downloads rely on API 34+: user-initiated data transfer jobs, HttpEngine, and the
        // in-platform AV1 decoder. The Play flavor has no downloads and keeps its own floor.
        create("foss") {
            dimension = "distribution"
            isDefault = true
            minSdk = 34
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
        }
        create("play") {
            dimension = "distribution"
            minSdk = 23
        }
        create("dev") {
            dimension = "distribution"
            minSdk = 34
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
    }

    buildFeatures {
        viewBinding = true
        // Version and flavor are recorded in each download's provenance manifest.
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            enableUnitTestCoverage = true
            enableAndroidTestCoverage = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
        }
    }

    // Share FOSS download sources with the emulator (dev) flavor.
    sourceSets {
        getByName("dev") {
            kotlin.srcDir("src/foss/java")
            res.srcDir("src/foss/res")
            manifest.srcFile("src/foss/AndroidManifest.xml")
        }
        // Tests for foss-only classes; src/test compiles against every flavor, including play.
        getByName("testDev") {
            kotlin.srcDir("src/testFoss/java")
        }
        // Device tests for the download job; run them on an emulator via the dev flavor.
        getByName("androidTestDev") {
            kotlin.srcDir("src/androidTestFoss/java")
        }
    }
}

/**
 * APK size budget for the F-Droid build. Fails when the arm64 foss release APK grows more than
 * 3% past the committed baseline in ytdlp/APK_SIZE_BUDGET; after an intentional increase,
 * update that file in the same change so the growth is reviewed.
 */
tasks.register("checkFossApkSize") {
    group = "verification"
    description = "Fails if the foss release APK exceeds ytdlp/APK_SIZE_BUDGET by more than 3%."
    dependsOn("assembleFossRelease")
    val budgetFile = rootProject.file("ytdlp/APK_SIZE_BUDGET")
    val apkDir = layout.buildDirectory.dir("outputs/apk/foss/release")
    inputs.file(budgetFile)
    doLast {
        val apk = apkDir.get().asFile.listFiles { f -> f.extension == "apk" }
            ?.maxByOrNull { it.lastModified() }
            ?: throw GradleException("No foss release APK in ${apkDir.get().asFile}")
        val budget = budgetFile.readLines()
            .map { it.substringBefore('#').trim() }
            .first { it.isNotEmpty() }
            .toLong()
        val limit = budget + budget * 3 / 100
        val size = apk.length()
        val delta = (size - budget) * 100.0 / budget
        println("foss APK: $size bytes (budget $budget, %+.1f%%)".format(delta))
        if (size > limit) {
            throw GradleException(
                "foss APK is $size bytes, more than 3% over the $budget-byte budget. " +
                    "If the growth is intended, update ytdlp/APK_SIZE_BUDGET.",
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation("com.google.zxing:core:3.5.3")

    compileOnly("com.google.android.gms:play-services-mlkit-barcode-scanning:18.3.1")
    compileOnly("com.google.android.gms:play-services-tasks:18.2.0")

    "fossImplementation"(project(":ytdlp"))
    "devImplementation"(project(":ytdlp"))
    "fossImplementation"(libs.kotlinx.coroutines.android)
    "devImplementation"(libs.kotlinx.coroutines.android)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.junit.jupiter:junit-jupiter:5.8.1")
    testImplementation("org.robolectric:robolectric:4.13")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("junit:junit:4.13.2")
}
