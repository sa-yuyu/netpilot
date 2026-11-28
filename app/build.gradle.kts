import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "io.github.netpilot"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "io.github.netpilot"
        minSdk = 31
        targetSdk = 35
        versionCode = (project.findProperty("netpilot.versionCode") as? String)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("netpilot.versionName") as? String)?.takeIf { it.isNotBlank() } ?: "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    val signingProps = Properties()
    val signingPropsFile = rootProject.file("local.properties")
    if (signingPropsFile.isFile) {
        signingPropsFile.inputStream().use { signingProps.load(it) }
    }
    val signingStoreFile = System.getenv("NETPILOT_STORE_FILE") ?: signingProps.getProperty("signing.storeFile")
    val signingStorePassword = System.getenv("NETPILOT_STORE_PASSWORD") ?: signingProps.getProperty("signing.storePassword")
    val signingKeyAlias = System.getenv("NETPILOT_KEY_ALIAS") ?: signingProps.getProperty("signing.keyAlias")
    val signingKeyPassword = System.getenv("NETPILOT_KEY_PASSWORD") ?: signingProps.getProperty("signing.keyPassword")
    if (!signingStoreFile.isNullOrBlank() &&
        file(signingStoreFile).isFile &&
        !signingStorePassword.isNullOrBlank() &&
        !signingKeyAlias.isNullOrBlank() &&
        !signingKeyPassword.isNullOrBlank()
    ) {
        signingConfigs {
            create("release") {
                storeFile = file(signingStoreFile)
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
        buildTypes {
            getByName("debug") {
                signingConfig = signingConfigs.getByName("release")
            }
            getByName("release") {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlinOptions {
        jvmTarget = "21"
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":engine"))

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("com.github.topjohnwu.libsu:core:6.0.0")
    implementation("com.github.topjohnwu.libsu:service:6.0.0")

    testImplementation("junit:junit:4.13.2")
}
