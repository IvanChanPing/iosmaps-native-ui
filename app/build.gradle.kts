import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.iosmaps.rea"
    // Native Compose needs UI 1.13; its Kyant capture dependency requires SDK 37.2.
    // Build-only platform selection; minSdk/targetSdk and renderer runtime gates remain unchanged.
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        // Logging/trace switch: gradle property -PiosmapsDiag=false turns DiagLog + FrameTrace off.
        // Diagnostics host (box collector) is injected at build time from env IOSMAPS_DIAG_HOST (GitHub secret in
        // private diagnostic builds); public builds leave it blank and every uploader stays off (no address in the repo).
        val diagHost = providers.environmentVariable("IOSMAPS_DIAG_HOST").orElse("").get().trimEnd('/')
        require(diagHost.isEmpty() || diagHost.matches(Regex("https://[A-Za-z0-9._:-]+")))
        buildConfigField("String", "DIAG_HOST", "\"$diagHost\"")
        buildConfigField("boolean", "DIAG", ((project.findProperty("iosmapsDiag")?.toString() ?: "true").toBoolean() && diagHost.isNotEmpty()).toString())
        // Standalone app (installs next to iOSMapsREA, never over it); namespace/R package stays com.iosmaps.rea.
        applicationId = "com.iosmaps.nativeui"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        // Google Maps SDK key (v1 map layer) from gitignored local.properties — never committed.
        // Imported, not `java.util.Properties()`: inside android{} `java` resolves to the java extension.
        val props = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
        manifestPlaceholders["MAPS_API_KEY"] = props.getProperty("MAPS_API_KEY", "")
        // Trim the Navigation SDK's native libs to the phone's ABI only (user 2026-11-30: unnecessary SDK stuff can go).
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { compose = true; buildConfig = true }
    // Jank (SDPU 2026-12-01): ship a NON-debuggable build. Google: debug builds "impose a performance cost" and
    // are not representative (developer.android.com/develop/ui/compose/performance). Same debug key as before so it
    // installs over the existing app as an update; no R8 shrinking (minify off) so nothing is stripped.
    // One fixed signing key for every build (user 2026-12-07: "Always use same key"), so each APK installs over the last.
    // CI decodes secret INU_DEBUG_KEYSTORE_BASE64 and exports INU_DEBUG_KEYSTORE_FILE; box copy:
    // /root/.config/keystores/iosmaps-native-ui.keystore (SHA-256 07:39:CF:38...E6:3C). Unset = default debug key.
    signingConfigs {
        getByName("debug") {
            System.getenv("INU_DEBUG_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let {
                storeFile = file(it); storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android"
            }
        }
    }
    buildTypes {
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true // Navigation SDK requirement
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    tasks.withType<KotlinCompile>().configureEach { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":map")) // Slice 1b: the retained browse map is the native renderer.
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0") // RefinePage lifecycle owner; API 23+/compile 37+.
    // Align compile/runtime Compose APIs for the selectable Native Compose blur renderer.
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    // Haze 2.2.0 (Apache-2.0): backdrop blur for the place card's see-through pinned header (iOS, user 2026-12-05).
    implementation("dev.chrisbanes.haze:haze:2.2.0")
    implementation("dev.chrisbanes.haze:haze-blur:2.2.0")
    // Runtime comparison: COUI captures the same header list (API 33 gated); blur-cmp owns only
    // enabled photo backdrop dialogs. Off creates neither its renderer nor its capture loop.
    implementation("io.github.suqi8.coui.kmp:coui-blur-android:2.1.0")
    implementation("io.github.ezoushen:blur-cmp:0.10.3")
    // Additional selectable engines use their own capture/render paths; inactive engines are not composed.
    implementation("com.github.skydoves:cloudy:1.0.0-alpha01")
    implementation("io.github.kyant0:backdrop:2.0.2")
    implementation("io.github.mrsluffy:blur-compose:1.0.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("ch.acra:acra-http:5.14.2") // crash reports (ACRA, open source) -> imelog/iosmaps-crash
    implementation("androidx.core:core-ktx:1.18.0")
    // DBG/jankstats (2026-12-05): official per-frame jank listener with UI-state tags (developer.android.com/studio/profile/jankstats; zero per-frame allocation since 1.0.0-alpha03).
    implementation("androidx.metrics:metrics-performance:1.0.0")
    // Composable names inside system traces (developer.android.com/develop/ui/compose/tooling/tracing); version from the Compose BOM (1.10.0).
    implementation("androidx.compose.runtime:runtime-tracing")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1") // installs Compose + library Baseline Profiles on first run for a sideloaded APK (developer.android.com/baselineprofiles)
    implementation("androidx.work:work-runtime-ktx:2.9.1") // Outbox delivery (retry/backoff, survives process death)
    // OpenTelemetry Android agent (official): slow/frozen frames, ANR, crash, lifecycle + logs, disk-buffered OTLP export
    implementation(platform("io.opentelemetry.android:opentelemetry-android-bom:1.9.0-alpha"))
    implementation("io.opentelemetry.android:android-agent")
    // Navigation SDK bundles the Maps SDK (docs: the two cannot be in one app) — replaces play-services-maps 19.2.0 (user 2026-11-29: Google SDK nav first).
    implementation("com.google.android.libraries.navigation:navigation:8.1.0")
    // Look Around (ported from applemaps-consumer-nav): Apple coverage tiles are protobuf; GroundMetadataTile is checked in as lite Java.
    implementation("com.google.protobuf:protobuf-javalite:3.22.3")
    // Flyover on-device decode (flyover/R3dCodec): Apple's style-100 height index is LZMA "alone" compressed; xz-java reads it.
    implementation("org.tukaani:xz:1.10")
    // Flyover tile downloads (AppleFlyoverSource): connection reuse + HTTP/2 where Apple offers it. Same version the
    // OpenTelemetry exporter already pulls in at runtime (5.5.1), declared so app code can compile against it.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    // JVM check of the on-device Flyover decoder vs the box's Python decoder (src/test, FlyoverCodecCheckTest); not shipped.
    testImplementation("junit:junit:4.13.2")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5") // Nav SDK 8.x requirement (setup docs table)
}
