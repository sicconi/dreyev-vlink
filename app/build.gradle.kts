import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    // Renders the dashboard screens to PNG on the JVM (no emulator): ./gradlew :app:recordPaparazziSideloadDebug
    id("app.cash.paparazzi")
}

// Upload key for Google Play. Never committed: it lives in keystore.properties (git-ignored)
// next to the .jks file, or in the VLINK_* environment variables. See docs/play-store/RELEASE.md.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? = keystoreProps.getProperty(key) ?: System.getenv(env)
val uploadStoreFile = signingValue("storeFile", "VLINK_UPLOAD_STORE_FILE")

var geminiKey = ""

android {
    namespace = "com.dreyev.vlink"
    compileSdk = 36

    defaultConfig {
        // Final Play package name. It can never change once the app is on Play.
        applicationId = "com.dreyev.vlink"
        minSdk = 28
        // Google Play requires API 36 for new apps and updates since Aug 31, 2026.
        targetSdk = 36
        // One version for both apps. Bump versionCode by 1 for every upload to Play; versionName is
        // what users see. Then ./gradlew :app:releaseBoth
        versionCode = 102
        versionName = "1.0.101"
        // Phones only: the detector library is ~20 MB per CPU type, so skip the emulator (x86) ones.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }

        // Google Maps key: put MAPS_API_KEY=... in local.properties (gitignored) or the
        // MAPS_API_KEY environment variable. Never commit it. Without a key the app falls
        // back to the offline breadcrumb trail.
        val mapsKey = (rootProject.file("local.properties").takeIf { it.exists() }
            ?.readLines()?.firstOrNull { it.startsWith("MAPS_API_KEY=") }?.substringAfter("=")?.trim()
            ?: System.getenv("MAPS_API_KEY") ?: "").trim()
        manifestPlaceholders["MAPS_API_KEY"] = mapsKey
        buildConfigField("boolean", "HAS_MAPS_KEY", if (mapsKey.isNotEmpty()) "true" else "false")
        // Gemini API key for the voice assistant, same rules: local.properties GEMINI_API_KEY=...
        // or the GEMINI_API_KEY environment variable, never committed. Without it the mic says the key is missing.
        // Only the AA flavor gets it: anyone can read a key out of a public download.
        geminiKey = (rootProject.file("local.properties").takeIf { it.exists() }
            ?.readLines()?.firstOrNull { it.startsWith("GEMINI_API_KEY=") }?.substringAfter("=")?.trim()
            ?: System.getenv("GEMINI_API_KEY") ?: "").trim()
    }

    signingConfigs {
        if (uploadStoreFile != null) {
            create("upload") {
                storeFile = rootProject.file(uploadStoreFile)
                storePassword = signingValue("storePassword", "VLINK_UPLOAD_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "VLINK_UPLOAD_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "VLINK_UPLOAD_KEY_PASSWORD")
            }
        }
    }

    flavorDimensions += "store"
    productFlavors {
        // The two apps share everything in src/main. The lines here, plus app/src/sideload, are the
        // only differences; the code reads them through data/Edition.kt.
        //
        // Public Google Play app: no Android Auto and none of the testing-only parts.
        create("play") {
            dimension = "store"
            buildConfigField("String", "GEMINI_API_KEY", "\"\"")
            buildConfigField("boolean", "LANE_MODEL", "false")
            buildConfigField("boolean", "VOICE_MODEL", "false")
        }
        // "dreyev VLink AA": adds the Android Auto module. Play internal testing only.
        // Different package, so it can sit next to the public app.
        create("sideload") {
            dimension = "store"
            applicationIdSuffix = ".sideload"
            versionNameSuffix = "-aa"
            buildConfigField("String", "GEMINI_API_KEY", "\"$geminiKey\"")
            buildConfigField("boolean", "LANE_MODEL", "true")
            buildConfigField("boolean", "VOICE_MODEL", "true")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the upload key when one is configured; otherwise the release output is
            // unsigned and Play will refuse it (debug builds are unaffected).
            signingConfig = signingConfigs.findByName("upload")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    // The detector model is memory-mapped from the APK, so it must stay uncompressed.
    androidResources { noCompress += listOf("tflite", "task") }
}

dependencies {
    implementation(project(":obd-core"))

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    // The car app library pulls in an old Fragment; ActivityResult APIs need 1.3+ (release lint check).
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    // Rear-camera event clips (optional setting)
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-video:1.4.1")
    implementation("com.google.guava:guava:33.3.1-android")
    // WebSocket for the Gemini Live API (spoken answers).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Play in-app updates (startup "Update now / Later").
    implementation("com.google.android.play:app-update-ktx:2.1.0")
    // Live vehicle detection (on-phone, offline)
    implementation("com.google.mediapipe:tasks-vision:1.3.0")
    // Lane model (TwinLiteNet) runs on the plain LiteRT interpreter, on the GPU when available.
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    implementation("com.google.ai.edge.litert:litert-gpu:1.4.2")
    implementation("com.google.ai.edge.litert:litert-gpu-api:1.4.2")
    "sideloadImplementation"("androidx.car.app:app:1.7.0")
    // Google Maps (phone map tab, GPS card and Android Auto map page)
    implementation("com.google.android.gms:play-services-maps:19.2.0")
    // Activity Recognition (driving detected -> wake the app and try the adapter).
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.google.maps.android:maps-compose:6.4.1")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}

/**
 * Both Google Play bundles in one go, from the same code and version:
 * app/build/outputs/release/dreyev-vlink-<version>-<code>.aab and dreyev-vlink-aa-<version>-<code>.aab.
 * Stops if a bundle is unsigned, or if anything that must stay out of the public app got into it.
 */
abstract class ReleaseBoth : DefaultTask() {
    @get:InputFile abstract val publicBundle: RegularFileProperty
    @get:InputFile abstract val aaBundle: RegularFileProperty
    @get:Input abstract val versionTag: Property<String>
    @get:Internal abstract val secret: Property<String>
    @get:OutputDirectory abstract val outDir: DirectoryProperty

    @TaskAction fun run() {
        val pub = publicBundle.get().asFile
        val aa = aaBundle.get().asFile
        val problems = check(pub, public = true) + check(aa, public = false)
        if (problems.isNotEmpty()) throw GradleException("Not ready for Google Play:\n" + problems.joinToString("\n") { "  - $it" })
        val out = outDir.get().asFile
        out.listFiles()?.filter { it.extension == "aab" }?.forEach { it.delete() }
        for ((f, name) in listOf(pub to "dreyev-vlink", aa to "dreyev-vlink-aa")) {
            val to = File(out, "$name-${versionTag.get()}.aab")
            f.copyTo(to, overwrite = true)
            logger.lifecycle("$to (${to.length() / 1_000_000} MB)")
        }
    }

    private fun check(bundle: File, public: Boolean): List<String> = ZipFile(bundle).use { zip ->
        val name = if (public) "public app" else "AA app"
        val found = ArrayList<String>()
        val entries = zip.entries().asSequence().toList()
        val names = entries.map { it.name }
        if (names.none { it.startsWith("META-INF/") && (it.endsWith(".RSA") || it.endsWith(".EC")) }) found += "$name: not signed with the upload key"
        // Text that marks each part, looked for in the compiled code and the manifest.
        val carLibrary = "androidx/car/app/"
        val carManifest = "androidx.car.app"
        val hits = HashSet<String>()
        for (e in entries) {
            if (!e.name.endsWith(".dex") && !e.name.endsWith("AndroidManifest.xml") && !e.name.endsWith("resources.pb")) continue
            val text = zip.getInputStream(e).use { String(it.readBytes(), Charsets.ISO_8859_1) }
            for (m in listOf(carLibrary, carManifest, secret.get())) if (m.isNotEmpty() && m in text) hits += m
        }
        val hasModels = names.any { "twinlite" in it || "wakeword/" in it }
        if (public) {
            if (carLibrary in hits || carManifest in hits) found += "$name: contains Android Auto code"
            if (secret.get() in hits) found += "$name: contains the Gemini API key"
            if (hasModels) found += "$name: contains the testing-only lane or voice model"
        } else {
            if (carLibrary !in hits || carManifest !in hits) found += "$name: Android Auto code is missing"
            if (secret.get().isEmpty()) found += "$name: built without GEMINI_API_KEY"
            if (!hasModels) found += "$name: the lane and voice models are missing"
        }
        found
    }
}

androidComponents {
    val both = tasks.register<ReleaseBoth>("releaseBoth") {
        group = "publishing"
        description = "Builds and checks the public and the AA bundle for Google Play."
        versionTag.set("${android.defaultConfig.versionName}-${android.defaultConfig.versionCode}")
        secret.set(geminiKey)
        outDir.set(layout.buildDirectory.dir("outputs/release"))
    }
    onVariants(selector().withBuildType("release")) { v ->
        val bundle = v.artifacts.get(com.android.build.api.artifact.SingleArtifact.BUNDLE)
        both.configure { (if (v.flavorName == "play") publicBundle else aaBundle).set(bundle) }
    }
}
