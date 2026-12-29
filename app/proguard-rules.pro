# ══════════════════════════════════════════════════════════════════════════════
# Bookself Android —— R8 keep 规则（release：minify + shrinkResources 已开启）
#
# 事实源：docs/SIGNING.md §6。改这里的任何一条都必须同步更新 §6 的「规则清单」。
#
# 原则：只 keep「按类名字符串反射加载 / 靠注解派发 / 被剪掉会静默失效」的东西，
# 不写 `-keep class ** { *; }` 式全量 keep —— 那等于没开 R8。
# 未在此列出的库（Compose、coroutines、androidx.*、Coil）依赖各自 AAR 下发的
# consumer rules（构建产物里的 outputs/mapping/release/configuration.txt 可核对）。
# ══════════════════════════════════════════════════════════════════════════════

# ── 0) 崩溃栈可读性：保留源文件名与行号（release 排障必需）─────────────────────
-keepattributes SourceFile,LineNumberTable
# 混淆后栈里仍显示原始文件名，不泄漏本地路径
-renamesourcefileattribute SourceFile

# 反射 / 序列化 / 注解处理需要读到的元数据
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,AnnotationDefault

# ── 1) SMBJ 0.13.0（com.hierynomus:smbj，SMB2/3 客户端）─────────────────────
# 反射点（读 smbj 字节码确认，不是猜测）：
#   * SmbConfig 用 Class.forName("com.hierynomus.smbj.auth.SpnegoAuthenticator$Factory")
#     注册 authenticator（NtlmAuthenticator$Factory 同型）——名字被改就认证直接失败；
#   * SmbConfig.getDefaultSecurityProvider() 里直接 new BCSecurityProvider，
#     即 SMB3 签名/加密默认走 BouncyCastle，`com.hierynomus.security.bc.*` 按算法名字符串选实现；
#   * Packet / SecurityDescriptor 解码依赖包内静态表，只 keep 名字不够（方法被内联会改变
#     异常语义，SmbClient 的断线判定就靠这些异常消息）。
-keep class com.hierynomus.** { *; }
-dontwarn com.hierynomus.**

# ── 2) mbassador 1.3.0（net.engio:mbassador，smbj 的事件总线）──────────────────
# smbj 的 SMBClient/Connection 用事件总线发布事件，mbassador 按 @Handler 注解反射扫描
# 并 invoke 监听方法：注解必须留在 class 文件里，方法必须能反射调用。
-keep class net.engio.mbassy.** { *; }
-keepclassmembers class ** {
    @net.engio.mbassy.listener.Handler <methods>;
}
# mbassador 的 EL 过滤器（@Handler(condition="...")）依赖 javax.el，Android 没有这个库。
# smbj 的 @Handler 从不设 condition，`ElFilter.isELAvailable()` 的 null 守卫让这段分支永不执行，
# 只需静默告警（否则 R8 直接报 missing class 中断构建）。
-dontwarn javax.el.**

# ── 3) BouncyCastle（smbj 带的 bcprov-jdk18on）──────────────────────────────
# PDFBox-Android 的 SecurityProvider 用
#   Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
#     .getDeclaredConstructor().newInstance()
# 注册 JCA provider；而 java.security.Provider 内部同样按「类名字符串」反射实例化算法实现。
# ⇒ provider 与其算法实现类的类名必须原样保留，只 keep 静态可达的部分不够。
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
# bcprov 引用了 Android 上不存在的 JDK 可选依赖，只需静默告警
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.awt.**

# ── 4) PDFBox-Android 2.0.27.0（TomRoush，含 shade 进来的 fontbox / harmony）────
# AAR 自带的 consumer rules 只覆盖 SecurityHandler 子类与 documentinterchange 包；
# 字体、CMap、glyphlist 等资源由 PDFBoxResourceLoader 从 assets 按路径加载，
# 编码表/字体工厂按类名查表 —— 保守起见整包 keep（体积由 pdfbox 自身决定，不用再赌）。
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-keep class com.tom_roush.harmony.** { *; }
-dontwarn com.tom_roush.pdfbox.**
-dontwarn com.tom_roush.fontbox.**

# JNI / native 方法：类名与 native 方法名必须保留（harmony awt 与将来可能的 native 库）
-keepclasseswithmembernames class * {
    native <methods>;
}

# ── 5) kotlinx-serialization 1.8.0（官方模板）──────────────────────────────
# @Serializable 生成的 `$serializer`、`Companion.serializer()` 被剪掉后，
# 运行时抛 SerializationException: Serializer for class 'X' is not found。
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
    <1>$Companion serializer();
    kotlinx.serialization.KSerializer serializer(...);
}

-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    <methods>;
}

# 应用自己的 @Serializable 模型（Book / BookRecord / ServerSettings / PdfMark /
# SidecarStore.* / ShelfCollectionStore.*）：都是 kotlinx-serialization 的反序列化目标，
# 类名 + 构造器 + serializer() 入口整体保留（JSON 键名来自生成的 SerialDescriptor，不依赖反射）。
-keep @kotlinx.serialization.Serializable class com.leo.bookself.** { *; }

# ── 6) slf4j 2.x（smbj 的日志门面）────────────────────────────────────────
# ServiceLoader 按 META-INF/services 里的类名实例化 provider，名字被混淆就静默降级成 NOP，
# 日志会整体消失（排障能力归零）。provider 很小，直接 keep。
-keep class org.slf4j.nop.** { *; }
-keep class org.slf4j.impl.** { *; }

# ── 7) 加密偏好（androidx.security-crypto + Tink 1.8.0）───────────────────
# Tink 自带 META-INF/proguard/protobuf.pro（shaded protobuf 的反射字段），R8 会自动读取；
# 这里只补 Tink 内部按类名加载的 registry 入口（KmsClients 走 ServiceLoader）。
-keep class com.google.crypto.tink.integration.android.** { *; }
-dontwarn com.google.crypto.tink.**

# ── 8) 应用内枚举（BookSortOrder / LibrarySource / ShelfFilter 等）─────────
# 显式保留 Kotlin 2.x EnumEntries（getEntries()）与标准 values()/valueOf()，
# 防止未来 AGP/R8 默认规则变化导致排序菜单遍历 BookSortOrder.entries 或恢复持久化枚举失败。
-keepclassmembers enum com.leo.bookself.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
    public static kotlin.enums.EnumEntries getEntries();
}