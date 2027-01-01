import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    jacoco
}

jacoco {
    toolVersion = "0.8.16"
}

android {
    namespace = "com.tx24.spicyplayer"
    compileSdk = 37

    /** A value from the git-ignored root `.env`, else the environment (CI). */
    fun localEnv(name: String): String {
        val dotEnv = rootProject.file(".env")
        val fromFile = if (!dotEnv.isFile) null else dotEnv.useLines { lines ->
            lines.map(String::trim)
                .firstOrNull { it.startsWith("$name=") }
                ?.substringAfter('=')?.trim()?.trim('"', '\'')
        }
        return fromFile ?: System.getenv(name).orEmpty()
    }

    defaultConfig {
        applicationId = "com.tx24.spicyplayer.next"
        minSdk = 23
        targetSdk = 36
        versionCode = 31
        versionName = "0.20.0"
        // A publishable (sl_pk_) key, made to ship in clients: SL rate-limits it per viewer IP.
        val clientKey = localEnv("SPICY_LYRICS_CLIENT_KEY")
        require(clientKey.isBlank() || Regex("sl_pk_[A-Za-z0-9_-]+").matches(clientKey)) {
            "SPICY_LYRICS_CLIENT_KEY must be a publishable sl_pk_ key (and nothing else on its line in .env)"
        }
        val key = clientKey.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "SPICY_LYRICS_CLIENT_KEY", "\"$key\"")
        // The project's own Umami site for anonymous usage stats. Blank (forks, local builds
        // without it) sends nothing.
        val umamiSite = localEnv("UMAMI_WEBSITE_ID")
        require(umamiSite.isBlank() || Regex("[0-9a-f-]{36}").matches(umamiSite)) { "UMAMI_WEBSITE_ID must be a UUID" }
        buildConfigField("String", "UMAMI_WEBSITE_ID", "\"$umamiSite\"")
        // Only release builds send; see the build types.
        buildConfigField("boolean", "USAGE_STATS", "false")
        val spotifyClientId = localEnv("SPOTIFY_CLIENT_ID")
        require(spotifyClientId.isBlank() || Regex("[0-9a-f]{32}").matches(spotifyClientId)) {
            "SPOTIFY_CLIENT_ID must be the 32-character client ID, not the secret's line or a URL"
        }
        buildConfigField("String", "SPOTIFY_CLIENT_ID", "\"$spotifyClientId\"")
        buildConfigField("boolean", "SELF_UPDATE", "true")
    }

    buildTypes {
        getByName("debug") {
            // Its own app next to the release one, so testing never touches the installed release.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            resValue("string", "app_name", "Spicy Lyrics Mobile Debug")
        }
        getByName("release") {
            // Shrunk and optimised: Compose runs noticeably slower unoptimised (debug builds are
            // also interpreted at first), so judge smoothness on this build, not on debug.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without the release keystore (a local build), sign with the debug key so it installs
            // over an earlier local release build. Never on CI: a release must fail unsigned.
            if (System.getenv("CI") == null) signingConfig = signingConfigs.getByName("debug")
            buildConfigField("boolean", "USAGE_STATS", "true")
        }
        // The release build as its own app, for measuring performance next to the installed release.
        create("profile") {
            initWith(getByName("release"))
            applicationIdSuffix = ".profile"
            versionNameSuffix = "-profile"
            buildConfigField("boolean", "USAGE_STATS", "false")
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            resValue("string", "app_name", "Spicy Lyrics Mobile Profile")
        }
        create("remote") {
            initWith(getByName("release"))
            applicationIdSuffix = ".remote"
            versionNameSuffix = "-remote"
            matchingFallbacks += "release"
            resValue("string", "app_name", "Spicy Remote")
            buildConfigField("boolean", "USAGE_STATS", "false")
            buildConfigField("boolean", "SELF_UPDATE", "false")
        }
    }

    val releaseStore = System.getenv("ANDROID_RELEASE_KEYSTORE")
    if (!releaseStore.isNullOrBlank()) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = System.getenv("ANDROID_RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_RELEASE_KEY_PASSWORD")
            }
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
        buildTypes.getByName("remote").signingConfig = signingConfigs.getByName("release")
    }

    // Android logging/clock calls are no-ops in JVM tests, so provider code runs there unchanged.
    testOptions {
        unitTests.isReturnDefaultValues = true
        // For the tests that draw screens (Robolectric).
        unitTests.isIncludeAndroidResources = true
        // PublicDocsTest reads these, so an edit to them must rerun the tests.
        unitTests.all {
            it.inputs.files(rootProject.file("CLAUDE.md"), rootProject.fileTree("docs"))
                .withPropertyName("publicDocs")
            it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
            it.systemProperty("screens", layout.buildDirectory.dir("outputs/screens").get().asFile.path)
            it.maxHeapSize = "2g"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }

    packaging.resources.excludes += "/META-INF/{CONTRIBUTORS.md,LICENSE.md,NOTICE.md,README.md}"

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

tasks.withType<Test>().configureEach {
    extensions.configure<JacocoTaskExtension> {
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
    if (name == "testDebugUnitTest") {
        extensions.configure<JacocoTaskExtension> {
            destinationFile = layout.buildDirectory.file("jacoco/testDebugUnitTest.exec").get().asFile
        }
        finalizedBy("jacocoDebugTestReport")
        doFirst {
            val execution = layout.buildDirectory.file("jacoco/testDebugUnitTest.exec").get().asFile
            if (execution.exists() && !execution.delete()) {
                throw GradleException("Could not remove stale JaCoCo execution data")
            }
        }
    }
}

val debugClassDirectories = listOf(
    "intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes",
    "tmp/kotlin-classes/debug",
    "intermediates/javac/debug/compileDebugJavaWithJavac/classes"
).map { path ->
    fileTree(layout.buildDirectory.dir(path)) {
        include("**/*.class")
        exclude("**/R.class", "**/R\$*.class", "**/BuildConfig.class")
    }
}

val validateDebugJacocoExecutionData = tasks.register("validateDebugJacocoExecutionData") {
    group = "verification"
    description = "Validates JaCoCo execution data from debug JVM tests."
    dependsOn("testDebugUnitTest")
    doLast {
        val execution = layout.buildDirectory.file("jacoco/testDebugUnitTest.exec").get().asFile
        if (!execution.isFile || execution.length() == 0L) {
            throw GradleException("JaCoCo execution data was not produced by :app:testDebugUnitTest")
        }
    }
}

tasks.register<JacocoReport>("jacocoDebugTestReport") {
    group = "verification"
    description = "Reports JaCoCo coverage for debug JVM tests."
    dependsOn("testDebugUnitTest", validateDebugJacocoExecutionData)
    executionData.setFrom(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec"))
    classDirectories.setFrom(debugClassDirectories)
    sourceDirectories.setFrom(files("src/main/java", "src/main/kotlin"))
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/debug/jacocoDebugTestReport.xml"))
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/debug/html"))
    }
}

dependencies {
    implementation(project(":core"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    // Backdrop blur for SL's glass controls (real blur on Android 12+, a tint below).
    implementation("dev.chrisbanes.haze:haze:1.7.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    // Animated covers: Apple Music's looping HLS artwork, muted, with a disk cache.
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("com.jakewharton.timber:timber:5.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.squareup.retrofit2:retrofit:3.0.0")
    implementation("com.squareup.retrofit2:converter-gson:3.0.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    implementation("javax.inject:javax.inject:1")
    // On-device translation with Gemini Nano, where the phone has it (AICore, Android 8+).
    implementation("com.google.mlkit:genai-prompt:1.0.0-beta4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(platform("androidx.compose:compose-bom:2026.09.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
}
