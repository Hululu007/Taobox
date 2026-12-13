plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.github.avbox.osc.tlsfp"
    compileSdk = libs.versions.compileSdk.get().toInt()
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += setOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // 只有预编译静态库存在时才编 native（CI 里先生成再构建）
    val prebuiltDir = file("src/main/jniPrebuilt")
    val hasPrebuilt = fileTree(prebuiltDir).matching { include("**/*.a") }.files.isNotEmpty()
    if (hasPrebuilt) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    // Kotlin 源码目录显式声明（AGP9 对 library 模块的 kotlin 目录约定不同）
    sourceSets {
        getByName("main") {
            java.directories += "src/main/kotlin"
            java.srcDir("src/main/java")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    // 只用 android.util.Log，无需额外依赖
}
