plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.jetbrains.kotlin.android)
    alias(libs.plugins.chaquopy)
}

import java.io.File

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

android {
    namespace = "org.gnosco.share2archivetoday.ytdlp"
    compileSdk = 37

    defaultConfig {
        // Only the foss/dev flavors consume this module, and both require API 34.
        minSdk = 34
        ndk {
            // App flavors filter further; include emulator ABI for :dev builds.
            // FOSS ships arm64-v8a only (Chaquopy + yt-dlp size/compat).
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        // In-app yt-dlp updates (signature-verified). A store whose policy forbids
        // downloading code can build with -Ps2a.ytdlpRuntimeUpdates=false.
        val runtimeUpdates = (project.findProperty("s2a.ytdlpRuntimeUpdates") as String?)?.toBoolean() ?: true
        buildConfigField("boolean", "YTDLP_RUNTIME_UPDATES", runtimeUpdates.toString())
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    sourceSets {
        // JsSandboxBridgeInstrumentedTest runs the vendored EJS solver scripts on device.
        getByName("androidTest") {
            assets.srcDir(rootProject.file("third_party/yt-dlp-ejs/yt_dlp_ejs/yt/solver"))
        }
    }
}

/**
 * App Python version. 3.13 rather than 3.14: Chaquopy's repository has Android wheels for
 * pycryptodomex on 3.13 but not 3.14, and without it yt-dlp decrypts AES-128 HLS in pure
 * Python. Chaquopy requires the build Python to have the same major.minor.
 */
val appPythonVersion = "3.13"

/**
 * Host Python for trim + Chaquopy. Prefer a project venv (no system Python required).
 *
 * Resolution order:
 * 1. S2A_BUILD_PYTHON / CHAQUOPY_BUILD_PYTHON
 * 2. Share2ArchiveToday/.venv/bin/python3, then python
 * 3. On PATH: python3.13, python3, then python
 */
fun findExecutable(vararg candidates: String): String? {
    val pathDirs = System.getenv("PATH")
        ?.split(File.pathSeparator)
        ?.filter { it.isNotBlank() }
        .orEmpty()
    for (name in candidates) {
        if (name.contains('/') || name.contains('\\')) {
            val direct = File(name)
            if (direct.canExecute()) return direct.absolutePath
            continue
        }
        for (dir in pathDirs) {
            val file = File(dir, name)
            if (file.canExecute()) return file.absolutePath
        }
    }
    return null
}

val hostPython: String = run {
    val env = sequenceOf("S2A_BUILD_PYTHON", "CHAQUOPY_BUILD_PYTHON")
        .mapNotNull { System.getenv(it)?.takeIf(String::isNotBlank) }
        .firstOrNull()
    if (env != null) return@run env

    val venv = sequenceOf("python3", "python")
        .map { rootProject.file(".venv/bin/$it") }
        .firstOrNull { it.canExecute() }
    if (venv != null) return@run venv.absolutePath

    findExecutable("python$appPythonVersion", "python3", "python")
        ?: "python3" // last resort; Exec/Chaquopy will surface a clear failure
}

/**
 * Check out the yt-dlp release in ytdlp/YTDLP_PIN (S2A_YTDLP_TAG / S2A_YTDLP_LATEST=1
 * override). No network when already on that tag. Bumping the pin is a deliberate step:
 * `tools/sync_ytdlp.py --latest`, which also writes ytdlp/UPSTREAM_DELTA.md.
 */
val ensureYtdlpPin by tasks.registering(Exec::class) {
    inputs.file(rootProject.file("tools/sync_ytdlp.py"))
    inputs.file(rootProject.file("ytdlp/YTDLP_PIN"))
    outputs.file(rootProject.file("third_party/yt-dlp/yt_dlp/version.py"))
    val forceLatest = System.getenv("S2A_YTDLP_LATEST").orEmpty() in setOf("1", "true", "yes")
    outputs.upToDateWhen { !forceLatest }
    workingDir = rootProject.projectDir
    commandLine(hostPython, "tools/sync_ytdlp.py", "--ensure")
}

val trimYtdlp by tasks.registering(Exec::class) {
    dependsOn(ensureYtdlpPin)
    val outDir = layout.buildDirectory.dir("generated/ytdlp")
    inputs.dir(rootProject.file("third_party/yt-dlp/yt_dlp"))
    inputs.dir(rootProject.file("third_party/yt-dlp-ejs"))
    inputs.file(rootProject.file("tools/trim_ytdlp.py"))
    inputs.file(rootProject.file("ytdlp/android_deltas.toml"))
    outputs.dir(outDir)
    workingDir = rootProject.projectDir
    commandLine(
        hostPython,
        "tools/trim_ytdlp.py",
        "--out",
        outDir.get().asFile.absolutePath,
    )
}

/**
 * Host-side tests for ytdlp_bridge.py against a local HTTP server.
 *
 * Covers the parts no JVM test can reach: real yt-dlp extraction, the native HLS
 * downloader, progress hooks, cancellation and sidecar collection. No network needed.
 */
val pythonBridgeTest by tasks.registering(Exec::class) {
    dependsOn(trimYtdlp)
    inputs.dir(layout.projectDirectory.dir("src/main/python"))
    inputs.dir(layout.projectDirectory.dir("src/test/python"))
    inputs.dir(layout.buildDirectory.dir("generated/ytdlp"))
    outputs.file(layout.buildDirectory.file("python-bridge-test.ok"))
    workingDir = rootProject.projectDir
    commandLine(hostPython, "ytdlp/src/test/python/test_ytdlp_bridge.py")
    doLast {
        layout.buildDirectory.file("python-bridge-test.ok").get().asFile.writeText("ok")
    }
}

/**
 * yt-dlp's own tests for what the app relies on (format selection, JS challenge provider
 * framework), run against the trimmed package that ships. Needs pytest in the build Python.
 */
val upstreamYtdlpTests by tasks.registering(Exec::class) {
    dependsOn(trimYtdlp)
    inputs.dir(layout.buildDirectory.dir("generated/ytdlp"))
    inputs.file(rootProject.file("ytdlp/android_deltas.toml"))
    outputs.file(layout.buildDirectory.file("upstream-tests.ok"))
    workingDir = rootProject.projectDir
    commandLine(hostPython, "ytdlp/src/test/python/run_upstream_tests.py")
    doLast {
        layout.buildDirectory.file("upstream-tests.ok").get().asFile.writeText("ok")
    }
}

tasks.named("check").configure { dependsOn(pythonBridgeTest, upstreamYtdlpTests) }

chaquopy {
    defaultConfig {
        version = appPythonVersion
        buildPython(hostPython)
        pip {
            // Native AES for yt-dlp's fallback HLS downloader (encrypted segments).
            install("pycryptodomex==3.21.0")
        }
        // Fail the build instead of silently shipping .py files compiled on-device.
        pyc {
            src = true
            pip = true
            stdlib = true
        }
        // EJS reads its solver scripts with importlib.resources; keep them as real files.
        extractPackages("yt_dlp_ejs", "yt_dlp.extractor.youtube.jsc._builtin.vendor")
    }
    sourceSets {
        getByName("main") {
            srcDir(layout.buildDirectory.dir("generated/ytdlp"))
        }
    }
}

/** The in-app updater only accepts releases signed by the key the pinned release ships. */
abstract class CopySigningKey : DefaultTask() {
    @get:InputFile
    abstract val key: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile.apply { mkdirs() }
        key.get().asFile.copyTo(File(out, "yt-dlp-signing-key.asc"), overwrite = true)
    }
}

val copyYtdlpSigningKey by tasks.registering(CopySigningKey::class) {
    dependsOn(ensureYtdlpPin)
    key.set(rootProject.layout.projectDirectory.file("third_party/yt-dlp/public.key"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyYtdlpSigningKey, CopySigningKey::outputDir)
    }
}

// Ensure trim runs before Chaquopy packages Python sources.
tasks.matching { it.name.startsWith("extractPython") || it.name.contains("Python", ignoreCase = false) }.configureEach {
    dependsOn(trimYtdlp)
}
tasks.named("preBuild").configure { dependsOn(trimYtdlp) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    // Muxers copy streams; Transformer is used only for the optional Share/1080p re-encode.
    implementation(libs.androidx.media3.muxer)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.javascriptengine)
    // WebView profiles for the challenge/sign-in sessions, BotGuard and the PhantomJS shim.
    implementation(libs.androidx.webkit)

    testImplementation("junit:junit:4.13.2")
    // Real org.json on the unit-test classpath; the android.jar stub throws instead.
    testImplementation("org.json:json:20240303")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("junit:junit:4.13.2")
}
