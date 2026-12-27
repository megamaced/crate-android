import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// Release-signing config is sourced from environment variables so the keystore
// never lands on disk in the repo. CI decodes ANDROID_RELEASE_KEYSTORE_BASE64
// into a file and exports ANDROID_RELEASE_KEYSTORE_FILE for this script; local
// signed builds export the same four vars from a shell-rc file. If any are
// absent the release build still works but produces an unsigned APK.
val releaseKeystoreFile: String? = System.getenv("ANDROID_RELEASE_KEYSTORE_FILE")
val releaseStorePassword: String? = System.getenv("ANDROID_RELEASE_STORE_PASSWORD")
val releaseKeyAlias: String? = System.getenv("ANDROID_RELEASE_KEY_ALIAS")
val releaseKeyPassword: String? = System.getenv("ANDROID_RELEASE_KEY_PASSWORD")
val hasReleaseSigningConfig =
    releaseKeystoreFile != null &&
        releaseStorePassword != null &&
        releaseKeyAlias != null &&
        releaseKeyPassword != null &&
        file(releaseKeystoreFile).exists()

val translationPolicy = JsonSlurper().parse(file("translation-policy.json")) as Map<*, *>
val publishedLocales = (translationPolicy["enabledLocales"] as List<*>).map { it as String }

android {
    namespace = "com.megamaced.crate"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.megamaced.crate"
        minSdk = 29
        targetSdk = 37
        versionCode = 39
        versionName = "1.25.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        if (hasReleaseSigningConfig) {
            create("release") {
                storeFile = file(releaseKeystoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigningConfig) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        // Required by Android-SingleSignOn, which calls Java library APIs
        // newer than some of the Android versions it supports.
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // Explicitly enabled languages from the release policy. Coverage is
        // reported in CI; it never changes this list automatically. See
        // docs/TRANSLATIONS.md for the first-release criteria.
        localeFilters += publishedLocales
        generateLocaleConfig = true
    }

    lint {
        // Weblate adds a language before every string in it is translated, and
        // an untranslated string falls back to English. Format-argument and
        // plural checks stay errors.
        informational += "MissingTranslation"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // AGP 9 strips prebuilt .so files from dependencies whenever an NDK is
        // resolvable, and packages them unstripped when one is not. That makes
        // the APK's bytes depend on the build machine, which breaks F-Droid's
        // reproducible-build comparison (v1.19.0 failed on four copies of
        // libdatastore_shared_counter.so). Keeping the symbols is
        // environment-independent by construction; pinning ndkVersion is not,
        // because a different NDK's llvm-strip need not emit identical bytes.
        // These are prebuilt dependency libraries, so none of our symbols are
        // involved and the cost is a few KB per ABI.
        jniLibs {
            keepDebugSymbols += "**/*.so"
        }
    }

    // AGP 8.x embeds an extra APK signing block ("Dependency metadata",
    // id 0x504B4453) intended for Play Console reporting. F-Droid's
    // `check apk` scanner rejects any non-standard signing block, so we
    // strip it from both the APK and AAB outputs.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    // Expose the exported Room schemas to the instrumented test suite so
    // MigrationTestHelper can resolve them at runtime.
    sourceSets {
        getByName("androidTest").assets.directories.add("$projectDir/schemas")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// F-Droid rebuilds this app from source and byte-compares against the APK
// published on the GitHub release. The ART baseline profile breaks that: AGP
// merges profiles out of dependency AARs (this app declares none of its own)
// and the resulting assets/dexopt/baseline.prof is not stable across build
// environments, which also perturbs classes.dex because the embedded profile
// drives dex layout. v1.19.0 failed to reproduce on exactly those two files.
//
// Matched by task name rather than by CompileArtProfileTask, which is AGP
// internal API and moves between versions.
tasks.configureEach {
    if (name.contains("ArtProfile")) {
        enabled = false
    }
}

// The per-app language list Android shows (generated from localeFilters) must
// name only languages Crate has strings for, and every language it ships must
// have them: each localeFilters entry needs its own values-<lang>/strings.xml,
// and the generated list is exactly English plus those.
val verifyLocales by tasks.registering {
    val shipped = android.androidResources.localeFilters.toSet() - "en"
    val catalogues = shipped.associateWith { layout.projectDirectory.file("src/main/res/values-$it/strings.xml").asFile }
    val generated =
        listOf("debug", "release").map {
            layout.buildDirectory.file("generated/res/localeConfig/$it/xml/_generated_res_locale_config.xml")
        }
    dependsOn("generateDebugLocaleConfig", "generateReleaseLocaleConfig")
    inputs.file("translation-policy.json")
    generated.forEach { inputs.file(it) }
    doLast {
        val missing = catalogues.filterValues { !it.isFile }.keys
        check(missing.isEmpty()) { "localeFilters ships $missing, which have no strings.xml" }
        val expected =
            setOf("en-US") +
                shipped.map { if (it.startsWith("b+")) it.removePrefix("b+").replace('+', '-') else it.replace("-r", "-") }
        generated.forEach { config ->
            val file = config.get().asFile
            val listed =
                Regex("""android:name="([^"]+)"""")
                    .findAll(file.readText())
                    .map { it.groupValues[1] }
                    .toSet()
            check(listed == expected) { "$file lists $listed, expected $expected" }
        }
    }
}

dependencies {
    // Core / Lifecycle / Activity
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.activity.compose)

    // Compose (BOM aligns transitive versions)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.window.size)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Navigation
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)

    // Browser (Custom Tabs for Nextcloud login)
    implementation(libs.androidx.browser)

    // WorkManager
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Secure storage (Tink-backed)
    implementation(libs.androidx.security.crypto)
    implementation(libs.tink.android)

    // EXIF (read orientation before stripping metadata via re-encode)
    implementation(libs.androidx.exifinterface)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    // Networking
    implementation(libs.retrofit.core)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging.interceptor)
    implementation(libs.kotlinx.serialization.json)

    // Image loading
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Barcode scanning (F-Droid friendly)
    implementation(libs.zxing.android.embedded)
    implementation(libs.zxing.core)

    // Sign-in through the Nextcloud Files app
    implementation(libs.nextcloud.sso)
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // Logging
    implementation(libs.timber)

    // Unit tests
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.okhttp.mockwebserver)

    // Instrumented tests
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)
}

ktlint {
    version.set("1.8.0")
    android.set(true)
    ignoreFailures.set(false)
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
    }
}
