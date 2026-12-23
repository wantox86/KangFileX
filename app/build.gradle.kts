plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Properti/env penandatanganan dibaca dari LUAR repo (~/.gradle/gradle.properties atau env). Lihat RELEASE.md.
fun signingProp(name: String): String? =
    (project.findProperty(name) as String?)?.takeIf { it.isNotBlank() }
        ?: System.getenv(name)?.takeIf { it.isNotBlank() }

val releaseKeystorePath = signingProp("KANGFILEX_KEYSTORE_PATH")
val releaseKeystorePassword = signingProp("KANGFILEX_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingProp("KANGFILEX_KEY_ALIAS")
val releaseKeyPassword = signingProp("KANGFILEX_KEY_PASSWORD")
val hasReleaseSigning = releaseKeystorePath != null && releaseKeystorePassword != null &&
    releaseKeyAlias != null && releaseKeyPassword != null
// HANYA verifikasi lokal: menandatangani build release dengan debug keystore. Jangan didistribusikan.
val debugSignRelease = project.findProperty("debugSignRelease") == "true"

android {
    namespace = "com.wantox86.kangfilex"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wantox86.kangfilex"
        minSdk = 29
        targetSdk = 35
        // Satu tempat untuk bump versi: gradle.properties (KANGFILEX_VERSION_CODE / KANGFILEX_VERSION_NAME).
        versionCode = (project.findProperty("KANGFILEX_VERSION_CODE") as String?)?.trim()?.toIntOrNull()
            ?: error("KANGFILEX_VERSION_CODE belum diset (atau bukan angka) di gradle.properties")
        versionName = (project.findProperty("KANGFILEX_VERSION_NAME") as String?)?.takeIf { it.isNotBlank() }
            ?: error("KANGFILEX_VERSION_NAME belum diset di gradle.properties")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = when {
                debugSignRelease -> signingConfigs.getByName("debug")
                hasReleaseSigning -> signingConfigs.getByName("release")
                else -> null // UNSIGNED: APK tidak bisa di-install sampai ditandatangani
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "META-INF/versions/**"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Tes integrasi SFTP/SMB/FTP manual (butuh server nyata) hanya ikut bila env KF_SFTP_IT_HOST / KF_SMB_IT_HOST / KF_FTP_IT_PYTHON diset.
        unitTests.all { test ->
            if (System.getenv("KF_SFTP_IT_HOST").isNullOrBlank()) {
                test.exclude("**/Sftp*ManualTest*")
            }
            if (System.getenv("KF_FTP_IT_PYTHON").isNullOrBlank()) {
                test.exclude("**/Ftp*ManualTest*")
            }
            if (System.getenv("KF_SMB_IT_HOST").isNullOrBlank()) {
                test.exclude("**/Smb*ManualTest*")
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.tink.android)
    implementation(libs.smbj)
    implementation(libs.commons.net)
    implementation(libs.jsch)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    debugImplementation(libs.androidx.ui.tooling)
}
