import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing comes from keystore.properties (git-ignored; see docs/RELEASE.md).
// Without it, release builds are signed with the debug key so they can still be sideloaded.
// It is looked for in the project root first, then in ~/.camora/ (to keep keys off the project drive).
// A relative storeFile is resolved next to the keystore.properties it came from.
val keystoreFile = listOf(rootProject.file("keystore.properties"), File(System.getProperty("user.home"), ".camora/keystore.properties"))
    .firstOrNull { it.exists() }
val keystoreProps = keystoreFile?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

android {
    namespace = "app.ipcamhub"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "app.ipcamhub"
        minSdk = 26
        targetSdk = 36
        // versionCode = major * 10000 + minor * 100 + patch (1.0.0 = 10000). Play needs it higher on every upload.
        versionCode = 10000
        versionName = "1.0.0"
        ndk {
            // UVCAndroid and the USB audio loopback use these same packaged native ABIs.
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DUVC_LIBUSB_DIR=${layout.buildDirectory.dir("generated/uvc-libusb").get().asFile.absolutePath}"
            }
        }
    }

    signingConfigs {
        if (keystoreProps != null) {
            create("release") {
                storeFile = File(keystoreFile!!.parentFile, keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    // "full" includes Chromecast (Google Play services, not free software); "foss" leaves it out for
    // F-Droid and IzzyOnDroid. Everything else is the same.
    flavorDimensions += "distribution"
    productFlavors {
        create("full") { dimension = "distribution" }
        create("foss") { dimension = "distribution" }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES")
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

// Reuse the exact libusb shared object already shipped by UVCAndroid. libuac
// links against this binary, so we do not load a second USB stack in-process.
val uvcLibusbOutput = layout.buildDirectory.dir("generated/uvc-libusb")
val extractUvcLibusb by tasks.registering {
    outputs.dir(uvcLibusbOutput)
    doLast {
        val artifacts = configurations.getByName("fullDebugRuntimeClasspath")
            .resolvedConfiguration.resolvedArtifacts
        val uvcAar = artifacts.firstOrNull {
            it.moduleVersion.id.group == "com.herohan" &&
                it.name.equals("UVCAndroid", ignoreCase = true)
        }?.file ?: throw GradleException("Could not resolve the UVCAndroid AAR needed by native USB audio")

        ZipFile(uvcAar).use { archive ->
            val entries = archive.entries()
            val found = mutableMapOf<String, java.util.zip.ZipEntry>()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                for (abi in listOf("arm64-v8a", "x86_64")) {
                    if (entry.isDirectory || !entry.name.startsWith("jni/$abi/")) continue
                    val filename = entry.name.substringAfterLast('/').lowercase()
                    if (filename.endsWith(".so") && filename.contains("usb") && !filename.contains("uvc")) {
                        found[abi] = entry
                    }
                }
            }

            for (abi in listOf("arm64-v8a", "x86_64")) {
                val entry = found[abi] ?: throw GradleException(
                    "UVCAndroid AAR does not contain a libusb shared library for $abi"
                )
                val destination = uvcLibusbOutput.get().file("$abi/${entry.name.substringAfterLast('/')}").get().asFile
                destination.parentFile.mkdirs()
                archive.getInputStream(entry).use { input ->
                    destination.outputStream().use { output -> input.copyTo(output) }
                }
                logger.lifecycle("Using UVCAndroid libusb for $abi: ${destination.name}")
            }
        }
    }
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) {
        dependsOn(extractUvcLibusb)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.datastore)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.rtsp)
    implementation(libs.media3.ui)
    implementation(libs.androidx.lifecycle.process)
    "fullImplementation"(libs.play.services.cast)
    implementation(libs.nanohttpd)
    implementation(libs.uvc.android)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
}
