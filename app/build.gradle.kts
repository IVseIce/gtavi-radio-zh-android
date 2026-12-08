plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gtaviradio.subtitles"
    compileSdk = 34
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.gtaviradio.subtitles"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "1.1.1"

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-O3", "-fno-math-errno")
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    flavorDimensions += "device"
    productFlavors {
        create("phone") { dimension = "device" }
        create("tv") {
            dimension = "device"
            applicationIdSuffix = ".tv"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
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
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.10"
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    androidResources {
        noCompress += listOf("bin", "sqlite")
    }
    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets", "../resources/apk_assets")
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.02.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.datastore:datastore-preferences:1.0.0")
}

val checkExternalPacks by tasks.registering {
    doLast {
        val packsRoot = rootProject.file("resources/apk_assets/packs")
        val requiredPacks = listOf("radio", "music", "npc")
        val requiredFiles = listOf("fp_index.bin", "subtitles.sqlite", "manifest.json")
        val missing = mutableListOf<String>()
        for (pack in requiredPacks) {
            for (f in requiredFiles) {
                val target = file("$packsRoot/$pack/$f")
                if (!target.exists() || target.length() == 0L) {
                    missing += "resources/apk_assets/packs/$pack/$f"
                }
            }
        }
        if (missing.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine()
                    appendLine("======================================================================")
                    appendLine(" 缺少构建所需的外部资源包文件 (Missing external pack assets):")
                    missing.take(6).forEach { appendLine("   - $it") }
                    if (missing.size > 6) appendLine("   ... 共缺少 ${missing.size} 个文件")
                    appendLine()
                    appendLine(" 请先通过以下任一方式准备资源包到 resources/ 目录后再编译：")
                    appendLine(" 1) 从 GameSub 完整包转换生成：")
                    appendLine("    python tools/import_gamesub_pack.py <GameSub目录> resources/apk_assets/packs")
                    appendLine(" 2) 或从项目 Releases 下载预打包的 base_packs.zip 并解压至：")
                    appendLine("    resources/apk_assets/packs/{radio,music,npc}/")
                    appendLine("======================================================================")
                }
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(checkExternalPacks)
}
