import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

fun loadGatewayBaseUrl(): String {
    val override = rootProject.file("config/gateway.properties")
    val example = rootProject.file("config/gateway.example.properties")
    val props = Properties()
    val source = if (override.exists()) override else example
    source.inputStream().use { props.load(it) }
    return props.getProperty("gatewayBaseUrl")?.trim().orEmpty()
        .ifEmpty { "https://watch-gateway.example.com" }
}

val signingNames = listOf(
    "VW_KEYSTORE_PATH",
    "VW_KEYSTORE_PASSWORD",
    "VW_KEY_ALIAS",
    "VW_KEY_PASSWORD",
)

// Environment variables take precedence over Gradle properties with the same names.
val signingValues = signingNames.associateWith { name ->
    providers.environmentVariable(name).orNull?.takeIf { it.isNotEmpty() }
        ?: providers.gradleProperty(name).orNull?.takeIf { it.isNotEmpty() }
}
val missingSigningValues = signingNames.filter { signingValues[it] == null }
val hasProjectSigning = missingSigningValues.isEmpty()

if (!hasProjectSigning) {
    if (missingSigningValues.size < signingNames.size) {
        throw GradleException(
            "Incomplete VehicleWatch signing configuration. Missing: " +
                missingSigningValues.joinToString(", "),
        )
    }
    logger.warn(
        "WARNING: VehicleWatch project signing key is not configured; " +
            "falling back to default debug signing. Such builds cannot update " +
            "an installation signed with a different key.",
    )
}

android {
    namespace = "dev.vehiclewatch.wear"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "dev.vehiclewatch.wear"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField(
            "String",
            "DEFAULT_GATEWAY_BASE_URL",
            "\"${loadGatewayBaseUrl()}\"",
        )
    }

    signingConfigs {
        if (hasProjectSigning) {
            create("vehiclewatch") {
                storeFile = rootProject.file(signingValues.getValue("VW_KEYSTORE_PATH")!!)
                storePassword = signingValues.getValue("VW_KEYSTORE_PASSWORD")
                keyAlias = signingValues.getValue("VW_KEY_ALIAS")
                keyPassword = signingValues.getValue("VW_KEY_PASSWORD")
            }
            create("release") {
                storeFile = rootProject.file(signingValues.getValue("VW_KEYSTORE_PATH")!!)
                storePassword = signingValues.getValue("VW_KEYSTORE_PASSWORD")
                keyAlias = signingValues.getValue("VW_KEY_ALIAS")
                keyPassword = signingValues.getValue("VW_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        val selectedSigningConfig = signingConfigs.getByName(
            if (hasProjectSigning) "vehiclewatch" else "debug",
        )
        debug {
            signingConfig = selectedSigningConfig
        }
        release {
            // Same stable key as debug, so a release APK updates the installed app in place.
            signingConfig = if (hasProjectSigning) signingConfigs.getByName("release") else selectedSigningConfig
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:crypto"))
    implementation(project(":core:network"))
    implementation(project(":core:proximity"))
    implementation(project(":core:data"))
    implementation(project(":feature:enrollment"))
    implementation(project(":feature:dashboard"))
    implementation(project(":feature:voice"))
    implementation(project(":feature:settings"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.wear)
    implementation(libs.androidx.wear.tiles)
    implementation(libs.androidx.wear.protolayout)
    implementation(libs.androidx.wear.complications.data)
    implementation(libs.androidx.wear.complications.data.source)
    implementation(libs.androidx.wear.complications.data.source.ktx)
    implementation(libs.androidx.concurrent.futures)

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.wear.compose.foundation)
    implementation(libs.androidx.wear.compose.material3)
    implementation(libs.androidx.wear.compose.navigation)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.wear.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
