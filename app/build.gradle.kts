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
        versionCode = 7
        versionName = "1.1.3"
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
            // ─── AND-P2-09 签名与压缩策略说明（改配置前先读 docs/SIGNING.md）───
            // 1) 签名必须与已发布的 1.1.x 一致（同一证书）：当前兼容签名证书
            //    SHA-256 = E6:7F:80:57:C4:05:6B:1C:1A:24:49:B3:A0:DE:CF:B9:
            //              73:6D:D3:EC:C8:2F:23:95:10:4E:4E:C3:76:5D:9D:B2
            //    （keystore: ~/.android/debug.keystore, alias androiddebugkey，
            //      完整指纹、备份与校验方法见 docs/SIGNING.md）。
            //    换签名后已装 1.1.x 的用户无法覆盖升级（install 会报
            //    INSTALL_FAILED_UPDATE_INCOMPATIBLE），因此在更换签名之前必须先
            //    规划迁移方案（旧包内引导下载安装 / 提示卸载重装 / 分发渠道过渡版本），
            //    不能只改 signingConfig 就发版。keystore 本体不入库，见 docs/SIGNING.md。
            // 2) isMinifyEnabled = false 是刻意保留的，不要为了减体积直接改成 true：
            //    开启 R8 之前必须先补齐 keep 规则并做真机回归，至少覆盖
            //    SMBJ（0.13.0，反射 + org.bouncycastle）、PDFBox-Android（JNI/资源加载）、
            //    kotlinx-serialization（@Serializable 生成的 serializer 会被剪掉），
            //    以及阅读计划/书架 JSON 的读写通路。keep 规则草案见 docs/SIGNING.md。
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
