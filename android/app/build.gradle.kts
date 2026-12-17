import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Bundle the signed ESP32-S3 bridge image (tools/build_firmware.sh) so Android can
// push updates over BLE OTA. The version shown in the app is read from the image
// itself, and must match protocol.h, so the label can never drift from the bytes.
val firmwareAssetsDir = layout.buildDirectory.dir("generated/firmwareAssets")
val prepareFirmwareAssets by tasks.registering {
    val binFile = rootProject.file("../firmware/build/Beambox.signed.bin")
    val protoFile = rootProject.file("../firmware/Beambox/protocol.h")
    inputs.file(protoFile)
    if (binFile.exists()) inputs.file(binFile)
    outputs.dir(firmwareAssetsDir)
    doLast {
        val outDir = firmwareAssetsDir.get().asFile
        outDir.deleteRecursively()
        outDir.mkdirs()
        if (binFile.exists()) {
            val bytes = binFile.readBytes()
            val tags = Regex("""BEAMBOX_FW_VERSION=(\d+);""")
                .findAll(String(bytes, Charsets.ISO_8859_1)).map { it.groupValues[1] }.toSet()
            val source = Regex("""#define\s+BMB_FW_VERSION\s+(\d+)""")
                .find(protoFile.readText())?.groupValues?.get(1)
            require(tags.size == 1 && tags.first() == source) {
                "Bridge image version $tags does not match protocol.h ($source). Run tools/build_firmware.sh."
            }
            binFile.copyTo(File(outDir, "bridge-firmware.bin"), overwrite = true)
            File(outDir, "bridge-firmware-version.txt").writeText(tags.first())
        }
    }
}

android {
    namespace = "com.beambox.app"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.beambox.oss"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val modelBaseUrl = (findProperty("beamboxModelBaseUrl") as String?).orEmpty().trim()
        require(modelBaseUrl.isEmpty() || modelBaseUrl.startsWith("https://")) {
            "beamboxModelBaseUrl must be an https:// URL"
        }
        buildConfigField("String", "MODEL_BASE_URL", "\"$modelBaseUrl\"")
        // MedASR is gated by Google's HAI-DEF terms, so it is never bundled here:
        // each user downloads it from their own server or imports the files.
        buildConfigField("boolean", "MEDASR", "false")

        // Whisper inference is the whole point of the app; ship only the ABI a
        // phone that can actually run it uses. 32-bit ARM would be unusably slow
        // and doubles the build time.
        ndk { abiFilters += "arm64-v8a" }

        externalNativeBuild {
            cmake { arguments += listOf("-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared") }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Optional release signing key, kept out of source control.
    // Without android/keystore.properties a release build is left unsigned.
    val keystoreProps = rootProject.file("keystore.properties")
    val uploadSigning = if (keystoreProps.exists()) {
        val props = Properties().apply { keystoreProps.inputStream().use { load(it) } }
        signingConfigs.create("upload") {
            storeFile = rootProject.file(props.getProperty("storeFile"))
            storePassword = props.getProperty("storePassword")
            keyAlias = props.getProperty("keyAlias")
            keyPassword = props.getProperty("keyPassword")
        }
    } else null

    buildTypes {
        release {
            signingConfig = uploadSigning
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }

    sourceSets.getByName("main").assets.srcDir(firmwareAssetsDir)

    androidResources {
        // ONNX Runtime loads a copied app-private file. Avoid wasting build
        // time trying to recompress an already dense 107 MB model.
        noCompress += "onnx"
    }

    testOptions {
        // Word repair logs what it changed. On the JVM that reaches an
        // android.util.Log stub, which throws unless stubs return defaults.
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        // The GGML model is downloaded at runtime, never packed into the APK.
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // Runtime-selected ggml backends are discovered by directory. Extract
        // native libraries so applicationInfo.nativeLibraryDir is enumerable.
        jniLibs.useLegacyPackaging = true
    }
}

tasks.named("preBuild").configure {
    dependsOn(prepareFirmwareAssets)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.onnxruntime.android)
    testImplementation(libs.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
