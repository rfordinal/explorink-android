import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// One place for the version. `versionName` is what the window, the notification
// and every recording's header report, so it has to identify the exact tree the
// APK came from -- a bare "0.2.0" on a sideloaded debug build tells you nothing
// about which of six builds is actually on the phone. Same reasoning as the
// firmware's TRAILINK_VERSION.
val appVersion = "0.3.15"
val appVersionCode = 27

fun gitDescribe(): String {
    fun run(vararg cmd: String): String = try {
        val p = ProcessBuilder(*cmd).directory(rootDir).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().use { it.readText() }.trim()
    } catch (t: Exception) {
        ""
    }
    val sha = run("git", "rev-parse", "--short", "HEAD")
    if (sha.isEmpty()) return ""
    // Scoped to this directory: unrelated edits elsewhere in the parent repo
    // (map specs, firmware worktrees) must not mark the app build dirty.
    val dirty = if (run("git", "status", "--porcelain", "--", ".").isNotEmpty()) "-dirty" else ""
    return "-g$sha$dirty"
}

// The upload key lives OUTSIDE any checkout, by default in
// ~/.config/explorink/android-release/, because losing it means Google has to
// reset the upload key before the app can be updated again. It first lived in
// a gitignored keystore/ inside a worktree and was nearly destroyed when that
// worktree was removed as ordinary post-merge cleanup -- a worktree is
// disposable and a signing key is not. EXPLORINK_KEYSTORE_PROPS overrides the
// location; keystore.file is resolved next to the properties file.
//
// Where neither exists -- CI, somebody else's clone -- bundleRelease still
// produces an unsigned artifact instead of failing the build.
val keystorePropsFile = file(
    System.getenv("EXPLORINK_KEYSTORE_PROPS")
        ?: "${System.getProperty("user.home")}/.config/explorink/android-release/keystore.properties"
)
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "org.explorink.gpsbridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.explorink.gpsbridge"
        minSdk = 31
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersion
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = File(keystorePropsFile.parentFile, keystoreProps.getProperty("keystore.file"))
                storePassword = keystoreProps.getProperty("keystore.password")
                keyAlias = keystoreProps.getProperty("keystore.alias")
                keyPassword = keystoreProps.getProperty("key.password")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // Debug builds carry the commit they were built from.
            versionNameSuffix = gitDescribe()
        }
        release {
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        }
    }

    buildFeatures {
        viewBinding = false
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // `./gradlew testDebugUnitTest -Psync.host=<firmware>/test/build/sync_channel/sync_channel_host`
        // runs SyncChannelHostTest against the device's own channel code. A project
        // property, not an env var: a Gradle daemon keeps the environment it was
        // started with, so an env var set later never reaches the test JVM.
        unitTests.all { test ->
            (project.findProperty("sync.host") as String?)?.let { test.systemProperty("sync.host", it) }
        }
    }
}

dependencies {
    // FileProvider for the share intent.
    // Pinned to the last release that compiles against SDK 36 (Android 16),
    // which is what this app targets. 1.19.0 demands SDK 37 / AGP 9.
    implementation("androidx.core:core-ktx:1.17.0")

    // Machine-readable codes (phase P5, `docs/android-wallet.md` section 13).
    // The second dependency this app has ever taken, and the reason is the verify
    // loop: a code is worthless unless the STORED asset decodes back, so the
    // library has to both write and read all six symbologies, offline.
    //
    // Pure Java, so the whole code path -- write, render, pack, decode, verify --
    // runs in `./gradlew test` on the laptop against fixtures from
    // `tools/walletgen.py`. That is what makes parity checkable at all; the
    // alternatives are native (zxing-cpp's Android AAR, 2.9 MB, JNI only) or
    // read-only (ML Kit barcode-scanning bundled, 9.9 MB, no writer), and neither
    // can be exercised in a JVM unit test. Costs and the full comparison:
    // `docs/android-wallet.md` section 13.
    implementation("com.google.zxing:core:3.5.3")

    // The activities are plain android.app.Activity, not AppCompatActivity, so
    // there is no LayoutInflater.Factory2 to swap <Button> for a themed
    // MaterialButton -- this dependency does NOT auto-style the existing plain
    // views (button coloring goes through android:buttonStyle in themes.xml
    // instead). Its one real job is supplying the
    // Theme.MaterialComponents.DayNight.NoActionBar parent, for day/night
    // token switching, ahead of the bottom-navigation step where actual
    // Material widgets will get used.
    implementation("com.google.android.material:material:1.12.0")

    // The 19-byte encoder, the transfer wire format and the tile-fetch state
    // machine are pure JVM code, so they are checked on the laptop rather than
    // only on the phone. `unitTests.isReturnDefaultValues` above is what lets
    // classes that call android.util.Log run here: without it every log line in
    // a class under test throws "not mocked", which would push the state machine
    // out of reach of the tests that matter most for it.
    testImplementation("junit:junit:4.13.2")
}
