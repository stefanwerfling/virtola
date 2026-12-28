import java.util.Properties

plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

val keyProperties: File = rootProject.file("key.properties")
val debugSignedRelease = providers.gradleProperty("virtola.debugSignedRelease").isPresent

android {
    namespace = "app.virtola"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        // TODO: Specify your own unique Application ID (https://developer.android.com/studio/build/application-id.html).
        applicationId = "app.virtola"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = flutter.minSdkVersion
        targetSdk = flutter.targetSdkVersion
        // Uses the version code from pubspec.yaml. When using split APKs, 1000 * ABI_VERSION
        // is added automatically by Flutter. (https://developer.android.com/studio/build/configure-apk-splits#configure-APK-versions)
        // You can force using the value of versionCode by specifying the `-P force-version-code-ignoring-abi=true`
        // flag during build.
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    // proot and its loader ship as lib*.so so Android extracts them to
    // nativeLibraryDir, the only app location it allows executing from.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // Release key: android/key.properties (never committed) with storeFile,
    // storePassword, keyAlias and keyPassword. Without it a release build
    // stops, unless asked for a debug-signed one for this machine only with
    // -Pvirtola.debugSignedRelease (never to be published).
    signingConfigs {
        if (keyProperties.exists()) {
            val keys = Properties().apply { keyProperties.inputStream().use(::load) }
            create("release") {
                storeFile = rootProject.file(keys.getProperty("storeFile"))
                storePassword = keys.getProperty("storePassword")
                keyAlias = keys.getProperty("keyAlias")
                keyPassword = keys.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = when {
                keyProperties.exists() -> signingConfigs.getByName("release")
                debugSignedRelease -> signingConfigs.getByName("debug")
                else -> null
            }
        }
    }
}

// Checked when a release is built, not when the project is configured, so
// debug builds and IDE syncs work without a release key.
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    doFirst {
        when {
            keyProperties.exists() -> {}
            debugSignedRelease -> logger.warn("Release signed with the DEBUG key (-Pvirtola.debugSignedRelease): not for publishing.")
            else -> throw GradleException(
                "No release key: create android/key.properties (see app/build.gradle.kts), " +
                    "build with --debug or --profile, or pass -Pvirtola.debugSignedRelease for a local-only release build.",
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

flutter {
    source = "../.."
}

dependencies {
    // XZ decompression for root filesystem archives (Android's tar has no xz).
    implementation("org.tukaani:xz:1.13")
    // Drivers for USB serial adapters (CDC-ACM, CH34x, CP210x, FTDI, PL2303).
    implementation("com.github.mik3y:usb-serial-for-android:3.12.0")

    testImplementation("junit:junit:4.13.2")
    // org.json as on Android; android.jar only has stubs of it for unit tests.
    testImplementation("org.json:json:20240303")
}
