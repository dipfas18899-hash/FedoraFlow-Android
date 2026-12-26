import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val versionPropsFile = rootProject.file("version.properties")
val versionProps = Properties().apply {
    if (versionPropsFile.isFile) {
        versionPropsFile.inputStream().use { load(it) }
    }
}
val propMajor = versionProps.getProperty("VERSION_MAJOR", "1").trim().toIntOrNull() ?: 1
val propMinor = versionProps.getProperty("VERSION_MINOR", "1").trim().toIntOrNull() ?: 1
val propPatch = versionProps.getProperty("VERSION_PATCH", "0").trim().toIntOrNull() ?: 0

val resolvedVersionName: String = (project.findProperty("versionName") as String?)
    ?.trim()
    ?.removePrefix("v")
    ?.takeIf { it.isNotEmpty() }
    ?: "$propMajor.$propMinor.$propPatch"

val resolvedVersionCode: Int = (project.findProperty("versionCode") as String?)
    ?.trim()
    ?.toIntOrNull()
    ?: run {
        val parts = resolvedVersionName.substringBefore("-").split(".")
        val maj = parts.getOrNull(0)?.toIntOrNull() ?: propMajor
        val min = parts.getOrNull(1)?.toIntOrNull() ?: propMinor
        val pat = parts.getOrNull(2)?.toIntOrNull() ?: propPatch
        (maj * 10_000) + (min * 100) + pat
    }

base {
    archivesName.set("FedoraFlow-v$resolvedVersionName")
}

android {
    namespace = "org.fedoraflow.app"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "org.fedoraflow.app"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        buildConfigField("String", "GITHUB_REPO", "\"dipfas18899-hash/FedoraFlow-Android\"")

        ndk {
            abiFilters += "arm64-v8a"
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    // Optional release signing via environment variables (used by CI if secrets are configured)
    val ksPath = System.getenv("FEDORAFLOW_KEYSTORE_PATH")
    val ksPass = System.getenv("FEDORAFLOW_KEYSTORE_PASSWORD")
    val keyAliasEnv = System.getenv("FEDORAFLOW_KEY_ALIAS")
    val keyPass = System.getenv("FEDORAFLOW_KEY_PASSWORD")
    if (!ksPath.isNullOrBlank() && !ksPass.isNullOrBlank() && !keyAliasEnv.isNullOrBlank() && !keyPass.isNullOrBlank()) {
        signingConfigs {
            create("releaseEnv") {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = keyAliasEnv
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ""
            isDebuggable = true
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("releaseEnv")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Required so standalone PRoot & PulseAudio executables (lib*.so) are extracted to nativeLibraryDir
            useLegacyPackaging = true
            pickFirsts += listOf("lib/arm64-v8a/libc++_shared.so")
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*"
            )
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
    }
}

// Copy guest bootstrap scripts into APK assets so runtime & bridges always have them offline
val copyBootstrapScripts = tasks.register<Copy>("copyBootstrapScripts") {
    from(rootProject.file("scripts/bootstrap"))
    into(layout.buildDirectory.dir("generated/bootstrapAssets/bootstrap"))
}

android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/bootstrapAssets"))
tasks.named("preBuild") { dependsOn(copyBootstrapScripts) }

// Enforce 16 KiB PT_LOAD ELF alignment on bundled native binaries when present
val verify16kAlignment = tasks.register<Exec>("verify16kAlignment") {
    group = "verification"
    description = "Verifies >= 16 KiB PT_LOAD ELF alignment on all bundled arm64-v8a .so payloads"
    commandLine(
        "python3",
        rootProject.file("scripts/verify_16k_alignment.py").absolutePath,
        file("src/main/jniLibs/arm64-v8a").absolutePath
    )
    isIgnoreExitValue = false
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:profiler"))
    implementation(project(":core:runtime"))
    implementation(project(":core:display"))
    implementation(project(":core:bridges"))
    implementation(project(":lorie"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.window.size)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.google.material)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.ai)
    implementation(libs.firebase.auth)
    implementation(libs.firebase.config)
    implementation(libs.firebase.firestore)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.org.json)
}

// Activate google-services resource generation automatically once google-services.json is placed in app/.
if (file("google-services.json").isFile) {
    apply(plugin = "com.google.gms.google-services")
}
