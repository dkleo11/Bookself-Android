import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// 发布签名：沿用 ~/.android/debug.keystore（与已发布的 1.1.x 同一证书，
// SHA-256 e67f8057…5d9db2，老用户可覆盖升级）。口令是公开的 "android"，
// keystore 本身不入库；在其他机器上若没有该文件则跳过签名，
// assembleRelease 仍产出 unsigned 包而不是配置失败。
val releaseKeystore = File(System.getProperty("user.home"), ".android/debug.keystore")

android {
    namespace = "com.leo.bookself"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.leo.bookself"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "1.1.1"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        create("release") {
            if (releaseKeystore.exists()) {
                storeFile = releaseKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseKeystore.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.02.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.9")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    // SMB2/3 client (same protocol semantics as AMSMB2 on iOS).
    implementation("com.hierynomus:smbj:0.13.0") {
        // PDFBox-Android already brings bcprov-jdk18on; keep a single provider.
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    }
    implementation("org.slf4j:slf4j-nop:2.0.16")

    // PDF text extraction (PDFBox-Android is Apache-2.0; rendering uses PdfRenderer).
    // SMBJ already brings bcprov-jdk18on; exclude PDFBox's duplicate BC 1.72 jars.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0") {
        exclude(group = "org.bouncycastle")
    }

    testImplementation("junit:junit:4.13.2")
}
