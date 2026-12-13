plugins {
    alias(libs.plugins.android.library)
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
        buildFeatures {
            prefab = true
        }
    }

    if (hasPrebuilt) {
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
}
