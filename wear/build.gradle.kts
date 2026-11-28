import groovy.json.JsonSlurper
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProperties = Properties().apply {
    providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.orNull
        ?.reader()
        ?.use(::load)
}

fun configured(name: String): String = (
    localProperties.getProperty(name)
        ?: providers.gradleProperty(name).orNull
        ?: providers.environmentVariable(name).orNull
    ).orEmpty().trim()

fun quoted(value: String): String = "\"" + value
    .replace("\\", "\\\\")
    .replace("\"", "\\\"") + "\""

fun firebaseConfig(path: String, packageName: String): Map<String, String> {
    if (path.isBlank()) return emptyMap()
    val text = providers.fileContents(rootProject.layout.projectDirectory.file(path)).asText.orNull
    check(text != null) { "AGENTIC_WEAR_FIREBASE_CONFIG_FILE does not exist: $path" }
    val root = JsonSlurper().parseText(text) as? Map<*, *>
        ?: error("Firebase config must contain a JSON object")
    val project = root["project_info"] as? Map<*, *>
        ?: error("Firebase config is missing project_info")
    val client = (root["client"] as? List<*>)
        ?.filterIsInstance<Map<*, *>>()
        ?.firstOrNull { candidate ->
            val info = candidate["client_info"] as? Map<*, *>
            val android = info?.get("android_client_info") as? Map<*, *>
            android?.get("package_name") == packageName
        }
        ?: error("Firebase config has no Android client for $packageName")
    val clientInfo = client["client_info"] as? Map<*, *>
        ?: error("Firebase client is missing client_info")
    val apiKey = (client["api_key"] as? List<*>)
        ?.filterIsInstance<Map<*, *>>()
        ?.firstOrNull()
        ?.get("current_key") as? String
    return mapOf(
        "applicationId" to (clientInfo["mobilesdk_app_id"] as? String).orEmpty(),
        "projectId" to (project["project_id"] as? String).orEmpty(),
        "apiKey" to apiKey.orEmpty(),
        "senderId" to (project["project_number"] as? String).orEmpty(),
    ).also { values ->
        check(values.values.all(String::isNotBlank)) { "Firebase config is incomplete" }
    }
}

val externalSigning = providers.gradleProperty("AGENTIC_WEAR_EXTERNAL_SIGNING").orNull == "true"
fun signingInput(name: String): String = if (externalSigning) "" else configured(name)
val releaseStoreFile = signingInput("ANDROID_RELEASE_STORE_FILE")
val releaseStorePassword = signingInput("ANDROID_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = signingInput("ANDROID_RELEASE_KEY_ALIAS")
val releaseKeyPassword = signingInput("ANDROID_RELEASE_KEY_PASSWORD")
val releaseSigningValues = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val releaseSigningConfigured = releaseSigningValues.all(String::isNotBlank)
check(releaseSigningValues.none(String::isNotBlank) || releaseSigningConfigured) {
    "Configure all four ANDROID_RELEASE_* values, or leave all four unset for an unsigned local release."
}

val appVersionCode = configured("AGENTIC_WEAR_VERSION_CODE").ifBlank { "1" }.toIntOrNull()
require(appVersionCode != null && appVersionCode > 0) {
    "AGENTIC_WEAR_VERSION_CODE must be a positive integer."
}
val appVersionName = configured("AGENTIC_WEAR_VERSION_NAME").ifBlank { "0.1.0" }
val explicitRelayUrl = configured("AGENTIC_WEAR_RELAY_URL")
val privateRelayUrl = configured("AGENTIC_WEAR_PRIVATE_RELAY_URL")
val feedbackEndpointUrl = configured("AGENTIC_WEAR_FEEDBACK_URL").ifBlank { "https://agentic-wear-feedback.cleanuxlabs.workers.dev" }
val configuredUpdateManifestUrl = configured("AGENTIC_WEAR_UPDATE_MANIFEST_URL")
val releaseUpdateManifestUrl = configuredUpdateManifestUrl.ifBlank {
    "https://raw.githubusercontent.com/Bughunter-Geek/agentic-wear/ota-alpha/update.json"
}
val configuredUpdateManifestFallbackUrl = configured("AGENTIC_WEAR_UPDATE_MANIFEST_FALLBACK_URL")
val releaseUpdateManifestFallbackUrl = configuredUpdateManifestFallbackUrl.ifBlank {
    "https://api.github.com/repos/Bughunter-Geek/agentic-wear/contents/update.json?ref=ota-alpha"
}
val configuredReleaseChannel = configured("AGENTIC_WEAR_RELEASE_CHANNEL")
// Public is the safe default. Private feed access is a compiled capability,
// never something an installed preference can grant to a public binary.
val updateDistribution = providers.gradleProperty("AGENTIC_WEAR_UPDATE_DISTRIBUTION")
    .orElse(providers.environmentVariable("AGENTIC_WEAR_UPDATE_DISTRIBUTION")).getOrElse("public")
require(updateDistribution in setOf("public", "private")) { "Unknown update distribution." }
val allowPrivateUpdates = updateDistribution == "private"
val testerTrack = providers.gradleProperty("AGENTIC_WEAR_TESTER_TRACK")
    .orElse(providers.environmentVariable("AGENTIC_WEAR_TESTER_TRACK"))
    .getOrElse(if (allowPrivateUpdates) "private" else "public")
require(testerTrack in setOf("public", "private") && (allowPrivateUpdates || testerTrack == "public")) {
    "Invalid tester artifact track for this distribution capability."
}
require(!allowPrivateUpdates || configuredReleaseChannel == "Private") {
    "Private update capability requires the Private build label."
}
require(configuredReleaseChannel != "Private" || allowPrivateUpdates) {
    "Private builds must explicitly select AGENTIC_WEAR_UPDATE_DISTRIBUTION=private."
}
require(configured("AGENTIC_WEAR_PRIVATE_UPDATES_ONLY") != "true" || allowPrivateUpdates) {
    "Private-only updates require the private build capability."
}
// Keep the owner's Kotlin catalog out of both public APKs. The public source
// export omits the owner source directory, including for self-built testers.
val ownerChangelogSource = "src/ownerChangelog/java"
val includeOwnerChangelog = testerTrack == "private" &&
    layout.projectDirectory.dir(ownerChangelogSource).asFile.isDirectory

val defaultRelayUrl = explicitRelayUrl.ifBlank {
    if (allowPrivateUpdates) "https://agentic-wear-relay.cleanuxlabs.workers.dev" else ""
}
val releaseChannel = configuredReleaseChannel.ifBlank { "Alpha" }
val developmentChannel = configuredReleaseChannel.ifBlank { "Development" }
val firebase = firebaseConfig(
    configured("AGENTIC_WEAR_FIREBASE_CONFIG_FILE"),
    "io.github.sirbughunter.agenticwear",
)
fun firebaseValue(property: String, fileKey: String): String =
    configured(property).ifBlank { firebase[fileKey].orEmpty() }

val liveVoiceRuntime = configured("AGENTIC_WEAR_LIVE_VOICE_RUNTIME") == "true"
val liveVoiceAbis = configured("AGENTIC_WEAR_LIVE_VOICE_ABI")
    .split(',').map(String::trim).filter(String::isNotBlank).toSet()
val liveVoiceLocales = configured("AGENTIC_WEAR_LIVE_VOICE_RESOURCE_LANGUAGES")
    .split(',').map(String::trim).filter(String::isNotBlank).toSet()
require(liveVoiceLocales.all { it.matches(Regex("[a-z]{2,3}(-r[A-Z]{2})?")) }) {
    "AGENTIC_WEAR_LIVE_VOICE_RESOURCE_LANGUAGES must contain Android resource language qualifiers."
}
require(liveVoiceAbis.all { it in setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }) {
    "AGENTIC_WEAR_LIVE_VOICE_ABI must contain supported comma-separated Android ABIs."
}
if (liveVoiceRuntime && configured("AGENTIC_WEAR_PRIVATE_UPDATES_ONLY") == "true") {
    require(liveVoiceAbis.isEmpty() || liveVoiceAbis.containsAll(setOf("armeabi-v7a", "arm64-v8a"))) {
        "Private live voice updates must retain both ARM32 and ARM64 watch support."
    }
}

android {
    namespace = "io.github.sirbughunter.agenticwear"
    compileSdk = 37

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "io.github.sirbughunter.agenticwear"
        minSdk = 31
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        if (liveVoiceRuntime && liveVoiceAbis.isNotEmpty()) {
            ndk { abiFilters += liveVoiceAbis }
        }
        if (liveVoiceRuntime && liveVoiceLocales.isNotEmpty()) {
            resourceConfigurations += liveVoiceLocales
        }

        buildConfigField("boolean", "LIVE_VOICE_RUNTIME", liveVoiceRuntime.toString())
        buildConfigField("String", "DEFAULT_RELAY_URL", quoted(if (allowPrivateUpdates &&
            privateRelayUrl.isNotBlank() &&
            defaultRelayUrl == "https://agentic-wear-relay.cleanuxlabs.workers.dev")
            privateRelayUrl else defaultRelayUrl))
        // Both tester tracks retain the migration; switchless public builds contain no mapping.
        buildConfigField("String", "RELAY_MIGRATION_FROM", quoted(if (allowPrivateUpdates && privateRelayUrl.isNotBlank())
            "https://agentic-wear-relay.cleanuxlabs.workers.dev" else ""))
        buildConfigField("String", "RELAY_MIGRATION_TO", quoted(if (allowPrivateUpdates)
            privateRelayUrl else ""))
        buildConfigField("String", "FIREBASE_APPLICATION_ID", quoted(firebaseValue("AGENTIC_WEAR_FIREBASE_APPLICATION_ID", "applicationId")))
        buildConfigField("String", "FIREBASE_PROJECT_ID", quoted(firebaseValue("AGENTIC_WEAR_FIREBASE_PROJECT_ID", "projectId")))
        buildConfigField("String", "FIREBASE_API_KEY", quoted(firebaseValue("AGENTIC_WEAR_FIREBASE_API_KEY", "apiKey")))
        buildConfigField("String", "FIREBASE_SENDER_ID", quoted(firebaseValue("AGENTIC_WEAR_FIREBASE_SENDER_ID", "senderId")))
        buildConfigField("String", "UPDATE_MANIFEST_URL", quoted(configuredUpdateManifestUrl))
        buildConfigField("String", "UPDATE_MANIFEST_FALLBACK_URL", quoted(configuredUpdateManifestFallbackUrl))
        buildConfigField("String", "RELEASE_CHANNEL", quoted(developmentChannel))
        buildConfigField("boolean", "PRIVATE_UPDATES_ONLY", (configured("AGENTIC_WEAR_PRIVATE_UPDATES_ONLY") == "true").toString())
        buildConfigField("boolean", "ALLOW_PRIVATE_UPDATES", allowPrivateUpdates.toString())
        buildConfigField("boolean", "PUBLIC_TRACK", (testerTrack == "public").toString())
        buildConfigField("boolean", "OWNER_CHANGELOG_INCLUDED", includeOwnerChangelog.toString())
        buildConfigField("String", "FEEDBACK_ENDPOINT_URL", quoted(feedbackEndpointUrl))
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    sourceSets.getByName("main").kotlin.directories.add(
        if (liveVoiceRuntime) "src/liveWebRtc/java" else "src/noLiveWebRtc/java",
    )
    sourceSets.getByName("main").kotlin.directories.add(
        if (includeOwnerChangelog) ownerChangelogSource else "src/publicChangelog/java",
    )
    sourceSets.getByName("main").assets.srcDir(
        "src/updateDistribution/" + (if (allowPrivateUpdates) "tester-$testerTrack" else "public") + "/assets",
    )

    if (liveVoiceRuntime && liveVoiceAbis.isNotEmpty()) {
        // Fit both ARM variants under the private relay's unchanged 8 MiB cap.
        // Android extracts compressed native libraries and DEX at installation.
        packaging.jniLibs.useLegacyPackaging = true
        packaging.dex.useLegacyPackaging = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            buildConfigField("String", "UPDATE_MANIFEST_URL", quoted(releaseUpdateManifestUrl))
            buildConfigField("String", "UPDATE_MANIFEST_FALLBACK_URL", quoted(releaseUpdateManifestFallbackUrl))
            buildConfigField("String", "RELEASE_CHANNEL", quoted(releaseChannel))
            signingConfig = if (releaseSigningConfigured) signingConfigs.getByName("release") else null
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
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

    // Full release lint contains the vital checks. AGP otherwise analyzes the
    // same sources twice, even when it skips the vital report. Keep the normal
    // vital safeguard for assembleRelease without explicit full lint.
    lint {
        val fullReleaseLintRequested = gradle.startParameter.taskNames.any {
            it in setOf("lintRelease", "wear:lintRelease", ":wear:lintRelease")
        }
        if (fullReleaseLintRequested) checkReleaseBuilds = false
    }

    packaging.resources.excludes += setOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "/META-INF/LICENSE.md",
        "/META-INF/LICENSE-notice.md",
    )
}

// Release builds run the unit suite against the release compilation they need anyway, rather than
// compiling a separate debug variant only for tests. AGP enables host tests for debug alone by default.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        variant.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }
}

dependencies {
    if (liveVoiceRuntime) implementation("io.github.webrtc-sdk:android-prefixed-stripped:150.7871.01")
    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    val firebaseBom = platform("com.google.firebase:firebase-bom:34.18.0")

    implementation(composeBom)
    implementation(firebaseBom)
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.fragment:fragment:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.wear.compose:compose-foundation:1.6.2")
    implementation("androidx.wear.compose:compose-material3:1.6.2")
    implementation("androidx.wear:wear-ongoing:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("com.google.firebase:firebase-messaging")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("dev.chrisbanes.haze:haze-android:1.6.10")
    implementation("androidx.wear.tiles:tiles:1.6.2")
    implementation("androidx.wear.protolayout:protolayout-material:1.4.2")
    implementation("androidx.concurrent:concurrent-futures:1.3.0")

    testImplementation("junit:junit:4.13.2")
    // Test-only: the Android stub jar throws for org.json, which PayloadCodec uses. Not shipped in the APK.
    testImplementation("org.json:json:20260719")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.8.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    // Use the supported InputManager lookup when Compose tests run on current Wear OS.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.8.0")
}
