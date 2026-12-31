import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.mtts.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mtts.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.3.3"

        // ★ 打包优化：只打 arm64-v8a（设备为 arm64），显著减小 APK 体积
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // 正式签名：凭据从 keystore.properties（本地，不入 git）读取；
    // CI 通过环境变量覆盖（GitHub Secrets）：MTTS_STORE_FILE/MTTS_STORE_PASSWORD/MTTS_KEY_ALIAS/MTTS_KEY_PASSWORD
    val keystoreProps = Properties().apply {
        val f = file("../keystore.properties")
        if (f.exists()) load(f.inputStream())
    }
    fun p(key: String, env: String, def: String) =
        System.getenv(env) ?: keystoreProps.getProperty(key) ?: def

    signingConfigs {
        create("release") {
            storeFile = file(p("storeFile", "MTTS_STORE_FILE", "../keystore/zuimeng.jks"))
            storePassword = p("storePassword", "MTTS_STORE_PASSWORD", "")
            keyAlias = p("keyAlias", "MTTS_KEY_ALIAS", "zuimeng")
            keyPassword = p("keyPassword", "MTTS_KEY_PASSWORD", "")
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("release")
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

    // release 构建不跑 lint（离线环境缺 lint-gradle 缓存；lint 由 CI/独立任务执行）
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        jniLibs {
            // 搜狗离线 SDK 需要从磁盘读取真实 .so 文件路径（frontModel/service_url），
            // 必须让 native 库解压到 nativeLibraryDir，而非经 APK 压缩（ZIP）直接加载。
            useLegacyPackaging = true
            // ★ sherpa-static.aar 的 x86/x86_64 分支仍带独立 libonnxruntime.so，
            //   与 onnxruntime-android:1.30.0 同名冲突（arm64-v8a 分支已静态链接，无冲突）。
            //   本项目 abiFilters 仅 arm64-v8a，不产出 x86，故直接取先出现者即可通过合并。
            pickFirsts += listOf(
                "lib/x86/libonnxruntime.so",
                "lib/x86_64/libonnxruntime.so",
            )
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    // ★ 本地 libs 目录下的 jar（commons-compress，sherpa 模型解压 tar.bz2 用）
    implementation(fileTree("libs") { include("*.jar") })

    // ★ 微软官方 ONNX Runtime for Android（AI 人名识别 NER：bert-mini 量化模型推理）
    //   走 Maven Central 官方依赖（避免 53MB AAR 二进制入库），自带 ai.onnxruntime Java API
    //   + libonnxruntime.so + libonnxruntime4j_jni.so
    //   ⚠️ 其 libonnxruntime.so 与现 jniLibs 内 sherpa 自带同名：jniLibs 已删除 sherpa 版，由本 AAR 提供唯一 1.30
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.30.0")
    // ★★ sherpa-onnx（静态链接 ONNX Runtime 版）
    //   用途：ZipVoice 零样本音色克隆 + 中文 ASR 参考文本转录
    //   为何选 static-link 版：arm64-v8a 的 libsherpa-onnx-jni.so 内部静态链接了 ORT，
    //   不额外提供 libonnxruntime.so，可避免与上面 onnxruntime-android:1.30.0 的同名 so 冲突。
    implementation(files("libs/sherpa-static.aar"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Network (httpx 对应)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // JSON
    implementation("com.google.code.gson:gson:2.11.0")

    // YAML 解析（语音包 config.yaml / engines.yaml，MultiTTS SnakeYAML !!.xxx 标签格式）
    implementation("org.yaml:snakeyaml:2.2")
    // ★ commons-compress 运行时依赖（BZip2/TAR 解包需要；commons-io 是它的传递依赖，缺失会 NoClassDefFoundError）
    implementation("commons-io:commons-io:2.16.1")

    // 微软嵌入式语音 SDK —— 提供完整 Java API + core.so + java.bindings.so
    // 嵌入式离线合成扩展库（embedded.tts/onnxruntime 等）官方 AAR 不含，由内置 jniLibs 补齐
    implementation("com.microsoft.cognitiveservices.speech:client-sdk-embedded:1.37.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
}
