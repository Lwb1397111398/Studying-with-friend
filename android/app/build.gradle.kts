plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// 版本号跟 git 提交数走：每推送一次自动 +1，手机端据此判断有没有新版本（应用自更新 M7）
val commitCount: Int = runCatching {
    providers.exec {
        workingDir(rootDir)
        commandLine("git", "rev-list", "--count", "HEAD")
    }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(1)

// 签名固定用仓库内这把钥匙（本机调试钥匙的副本）：手机上已装的包与云端构建的包
// 签名一致，覆盖安装不需要卸载（个人应用 + 私有仓库，风险可控，M7）
val appKeystore = rootProject.file("keystore/app.keystore")

android {
    namespace = "com.studyfriend.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.studyfriend.app"
        minSdk = 26
        targetSdk = 35
        versionCode = commitCount
        versionName = "0.1.$commitCount"
    }

    signingConfigs {
        if (appKeystore.exists()) {
            create("app") {
                storeFile = appKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            // R8 开启（2026-10 优化批次）：代码压缩 + 资源裁剪；keep 规则见 proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("app")
            // 批A瘦身：release 只打 arm64（老板平板/主流安卓设备都是 arm64），136MB→约70MB，
            // 自更新全量下载直接省一半流量。debug 保持全 ABI——x86_64 模拟器仍可装调试包
            ndk { abiFilters += "arm64-v8a" }
        }
        debug {
            // debug 也锁同一把钥匙：换电脑/CI 构建的调试包签名不变，仍可互相覆盖安装
            signingConfig = signingConfigs.findByName("app")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        jniLibs {
            // sherpa-onnx aar 与 microsoft onnxruntime-android 都带 libonnxruntime.so：
            // 保留先声明的 sherpa 版（其 JNI so 与该版本配套；共享微软版实测失败，见依赖处注释）
            pickFirsts += "**/libonnxruntime.so"
        }
    }
    buildFeatures {
        compose = true
        // 应用自更新（M7）：设置页读 BuildConfig.VERSION_CODE/NAME 做版本比较
        buildConfig = true
    }
    sourceSets {
        // schema JSON 挂 debug 源集：Robolectric 单测读 debug merged assets，
        // MigrationTestHelper 才能拿到 1.json/2.json；release 包不含 schema
        getByName("debug") {
            assets.srcDir("$projectDir/schemas")
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                // 低内存机器：限制测试 JVM 堆，避免与 Gradle 同跑时把系统内存挤爆
                test.maxHeapSize = "512m"
                // Robolectric 的 android-all 依赖默认直连 repo1.maven.org，
                // 该 key 只认 JVM 系统属性（robolectric.properties 里写无效）
                test.systemProperty("robolectric.dependency.repo.url", "https://maven.aliyun.com/repository/public")
                test.systemProperty("robolectric.dependency.repo.id", "aliyun")
            }
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    // sherpa-onnx 离线朗读引擎（TTS 双模式之「本地模型」）。官方完整 aar 自带 libonnxruntime.so，
    // 与下方 microsoft onnxruntime-android 的同名 so 冲突 → packaging pickFirst 保留先声明的
    // sherpa 版（其 JNI so 与自带 ort 配套；实测共享微软 1.22.0 失败——其 ort 符号带
    // @@VERS_1.22.0 版本标签，sherpa JNI 的裸符号引用在 bionic linker 解析不到）。
    // OCR（微软 Java API 跑 sherpa 的 ort native）兼容性以 OCR 功能实测为准
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("sherpa-onnx-*.aar"))))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.navigation:navigation-compose:2.8.4")
    // 视觉后台队列（OPT-F）：系统托管的持久化后台任务，进程被杀/设备重启自动续跑
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // FSRS-6 间隔重复算法（P0-① 复习排期升级，MIT）。Jackson 传递依赖必须保留：库的类加载期
    // 就引用 jackson-core 异常类型（实测排除后 Fsrs 初始化 NoClassDefFoundError）。
    // 我们从不调 toJson/fromJson，R8 会把这条不可达路径连同 Jackson 一起剥掉——release 体积不受影响
    implementation("io.github.open-spaced-repetition:fsrs:1.0.0")
    // PDF 文本提取（pdfbox 2.0 的 Android 移植）
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    // P6b OCR 推理（PP-OCRv5 mobile det+rec；模型 ~21MB 不进 APK，走 S5 GitHub Release 下载）
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    // JBIG2 等解码缺口不走 ImageIO 插件（Android 无 javax.imageio，装了也轮不到）——
    // 统一由系统 PdfRenderer 兜底渲染（PdfFigureExtractor.renderAndSave，J2 实测救回 4 张）
    // Edge 在线朗读（TTS 三模式之「Edge 在线」）：Edge 浏览器「大声朗读」走 WebSocket 协议，
    // java.net.http 要 API 34+，minSdk 26 只能用 OkHttp 的 WebSocket 客户端
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 第 4 期标准锁屏听书：MediaSessionCompat 与 NotificationCompat.MediaStyle 轻量化媒控支持
    implementation("androidx.media:media:1.7.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.room:room-testing:2.6.1")
    // EdgeTtsClient 协议测试：MockWebServer 起 ws:// 服务端按 Edge 协议回包
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // JVM 单测里 org.json 是 Android stub（方法全抛 not mocked），KitBookParserTest 用真实现顶替
    testImplementation("org.json:json:20240303")
    // Compose UI 冒烟测试（M4a：章目录/阅读页渲染）；manifest 须随 debug 变体合并
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
