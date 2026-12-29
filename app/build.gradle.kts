import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// ─── 发布签名：正式 release keystore（2026-12-18 起）───
//
// 属性文件（不入库，权限 600）：~/.bookself-release/keystore.properties
//   storeFile / storePassword / keyAlias / keyPassword
// CI 可用环境变量覆盖：BOOKSELF_KEYSTORE_FILE / BOOKSELF_KEYSTORE_PASSWORD /
//   BOOKSELF_KEY_ALIAS / BOOKSELF_KEY_PASSWORD（见 docs/SIGNING.md §4）。
//
// 找不到 keystore 时**不**回退到 debug 签名，直接产出 unsigned 包：
// 宁可构建失败在安装期，也不能用错证书签出一个"看着能装、老用户装不上"的包。
// 证书变更的兼容性后果见 docs/SIGNING.md §3。
val keystorePropsFile = File(System.getProperty("user.home"), ".bookself-release/keystore.properties")
val signingProps = Properties().apply {
    if (keystorePropsFile.isFile) keystorePropsFile.inputStream().use { load(it) }
}

fun signingValue(envName: String, propName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() } ?: signingProps.getProperty(propName)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("BOOKSELF_KEYSTORE_FILE", "storeFile")?.let { File(it) }
val hasReleaseKeystore = releaseStoreFile?.isFile == true

if (!hasReleaseKeystore) {
    logger.warn(
        "[bookself] 未找到发布 keystore（$keystorePropsFile 或 BOOKSELF_KEYSTORE_FILE），" +
            "assembleRelease 将产出 unsigned 包。发布流程见 docs/SIGNING.md。"
    )
}

android {
    namespace = "com.leo.bookself"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.leo.bookself"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "1.2.2"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        create("release") {
            if (hasReleaseKeystore) {
                storeFile = releaseStoreFile
                storePassword = signingValue("BOOKSELF_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("BOOKSELF_KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("BOOKSELF_KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // ─── AND-P2-09 签名与压缩策略说明（改配置前先读 docs/SIGNING.md）───
            // 1) 2026-12-18 起 release 使用正式 release keystore：
            //    CN=Bookself, O=dkleo11，RSA 4096，SHA-256 = C3:32:9A:05:FA:30:37:04:
            //    83:AA:B4:AB:00:0B:17:92:B7:A7:8A:F0:37:66:AE:B1:A8:55:FC:4E:ED:58:B3:F3
            //    （keystore ~/.bookself-release/release.jks + 同目录 keystore.properties，
            //      均不入库；完整指纹、归档与校验方法见 docs/SIGNING.md §1/§2）。
            //    ⚠ 与已发布 1.1.x 使用的 debug 证书（E6:7F:80:57…5D:9D:B2）不同：
            //    已装 1.1.x 的用户无法覆盖升级（install 报
            //    INSTALL_FAILED_UPDATE_INCOMPATIBLE），必须卸载重装。
            //    迁移引导见 docs/SIGNING.md §3，未走完迁移流程前不要发正式版。
            // 2) 2026-12-19 起开启 R8（minify + 资源压缩），keep 规则在 app/proguard-rules.pro：
            //    SMBJ（Class.forName 加载 authenticator + 默认 BCSecurityProvider）、
            //    BouncyCastle（PDFBox 用 Class.forName 注册 JCA provider，算法实现按类名反射）、
            //    PDFBox-Android（字体/CMap/glyphlist 按路径与类名加载）、
            //    kotlinx-serialization（@Serializable 的 $serializer 会被剪掉）。
            //    规则清单与回滚方式见 docs/SIGNING.md §6；真机回归未过前不要删规则。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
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
