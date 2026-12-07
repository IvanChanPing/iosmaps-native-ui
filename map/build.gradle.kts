// :map — the native iOS-tile map renderer (IvanChanPing/iosmaps-native-test, renderer-core @ 1bc6866) built as a
// LIBRARY for this app. Sources are read in place from renderer-core/android-demo/app/src/main so renderer-core stays
// byte-identical to upstream and later upstream fixes can be copied straight in. Only this file and
// map/src/main/AndroidManifest.xml are ours: no launcher activity and no Application declaration (the host app owns
// both; upstream RendererApp.kt still compiles but is never registered — IosMapsApp takes over its duties).
plugins { id("com.android.library") }

// Same contract as upstream android-demo/app/build.gradle.kts: private diagnostic builds inject the destination via env,
// public builds keep an empty default (no box address in the public repo).
val diagnosticUrl = providers.environmentVariable("NATIVE_TEST_DIAGNOSTIC_URL").orElse("").get()
require(diagnosticUrl.isEmpty() || diagnosticUrl.matches(Regex("https://[A-Za-z0-9._:/-]+/iosmaps-renderer-perf")))
val diagnosticBuildId = providers.environmentVariable("GITHUB_SHA").orElse("local").get().take(40)
val navTtsToken = providers.environmentVariable("NAV_TTS_TOKEN").orElse("").get()
require(navTtsToken.matches(Regex("[0-9a-f]*")))

android {
    namespace = "com.iosmaps.renderer.demo"
    compileSdk = 37
    defaultConfig {
        minSdk = 26
        buildConfigField("String", "DIAGNOSTIC_URL", "\"$diagnosticUrl\"")
        buildConfigField("String", "DIAGNOSTIC_BUILD_ID", "\"$diagnosticBuildId\"")
        buildConfigField("String", "NAV_TTS_TOKEN", "\"$navTtsToken\"")
        externalNativeBuild { cmake { cppFlags += "-std=c++17" } }
        ndk { abiFilters += "arm64-v8a" } // match :app (phone ABI only)
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    externalNativeBuild { cmake { path = file("../renderer-core/CMakeLists.txt") } }
}

// Source sets go through the AGP 9 public DSL type explicitly. CI run 47825707140 failed with a ClassCastException:
// `android { sourceSets.getByName("main") { } }` compiled against the OLD com.android.build.gradle.api.AndroidLibrarySourceSet,
// but AGP 9's container holds com.android.build.api.dsl.AndroidLibrarySourceSet (verified with javap on gradle-api-9.2.0.jar).
// Built-in Kotlin compiles .kt only from the `kotlin` set (developer.android.com/build/migrate-to-built-in-kotlin), and the
// renderer mixes .java and .kt in one folder, so the folder goes into both sets.
extensions.configure<com.android.build.api.dsl.LibraryExtension> {
    sourceSets.named("main") {
        val up = "../renderer-core/android-demo/app/src/main"
        java.directories += "$up/java"
        kotlin.directories += "$up/java"
        assets.directories += "$up/assets"
        manifest.srcFile("src/main/AndroidManifest.xml")
    }
}

dependencies {
    implementation("com.google.protobuf:protobuf-javalite:3.22.3")
    implementation("ch.acra:acra-http:5.14.2")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.tukaani:xz:1.10")
    implementation("com.google.mlkit:genai-text-to-speech:1.0.0-alpha1")
}
