import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.example.z_editor"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.example.pvz2leveleditor"
        minSdk = 24
        targetSdk = 36
        versionCode = 39
        versionName = "1.3.9"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 诊断夹具（PamDumpTest 等）靠系统属性开关，而 `gradle -Dfoo=1` 只落在 Gradle 自己的 JVM 上，
    // 不会传给 fork 出来的测试 JVM —— 不转发的话文档里那条命令永远静默跳过。
    testOptions {
        // 生产代码里的 android.util.Log 在单测 JVM 上是未实现桩，一调就抛 RuntimeException，
        // 会把“日志所在的容错分支”伪装成测试失败。返回默认值让日志变成 no-op。
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.systemProperty("pam.dump", System.getProperty("pam.dump") ?: "")
        }
    }

    signingConfigs {
        create("release") {
            val keystorePropertiesFile = rootProject.file("local.properties")
            val keystoreProperties = Properties()
            if (keystorePropertiesFile.exists()) {
                keystoreProperties.load(FileInputStream(keystorePropertiesFile))
            }

            keyAlias = keystoreProperties.getProperty("signing.key.alias")
            keyPassword = keystoreProperties.getProperty("signing.key.password")
            storePassword = keystoreProperties.getProperty("signing.store.password")

            val storeFilePath = keystoreProperties.getProperty("signing.store.file")
            if (storeFilePath != null) {
                storeFile = rootProject.file(storeFilePath)
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
}

configurations.forEach {
    it.exclude(group = "com.google.guava", module = "listenablefuture")
}

dependencies {
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.compiler)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.remote.creation.core)
    implementation(libs.gson)
    implementation(libs.xz)
    // Android 端 zstd：AAR 带各 ABI 的 .so；单测另用同名 jar（带桌面 native）。
    implementation("com.github.luben:zstd-jni:${libs.versions.zstd.get()}@aar")
    // 仅供 IDE 索引：部分 IDE 不把 artifact-only（`@aar`）依赖里的 classes.jar 建进代码模型，
    // 会在 import 处报 Unresolved reference，而 Gradle 构建本身正常。compileOnly 不进 APK。
    compileOnly(libs.zstd.jni)
    testImplementation(libs.zstd.jni)
    implementation("androidx.appcompat:appcompat:1.6.1")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
