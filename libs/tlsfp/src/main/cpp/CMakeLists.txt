cmake_minimum_required(VERSION 3.22.1)
project(tlsfp C CXX)

# ============================================================================
# TLS 浏览器指纹模块（curl-impersonate / BoringSSL 移植）
#
# 目的：让下载请求的 TLS 握手特征（JA3/JA4）与真实 Chrome 一致，
#       绕过 CDN 对非浏览器客户端的限速/拒绝。
#
# 来源：https://github.com/lwthiker/curl-impersonate （MIT/Apache-2.0）
#       BoringSSL：https://boringssl.googlesource.com/boringssl （OpenSSL/ISC）
#
# 构建产物：
#   libtlsfp.so —— 对外只暴露 JNI_OnLoad + 一组 tlfp_* 函数
#
# 依赖在 CI 里预编译好后放在 jniPrebuilt/ 目录（见 build_prebuilt.sh）：
#   jniPrebuilt/arm64-v8a/libcurl-impersonate.a   （含 BoringSSL/nghttp2/brotli 静态库）
# ============================================================================

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

# Android STL：c++_shared（AGP 9 的 CmakeOptions.arguments 已废弃，参数在 CMakeLists 内部设置）
set(ANDROID_STL c++_shared)
set(CMAKE_ANDROID_STL c++_shared)

add_library(tlsfp SHARED tlsfp_jni.c)

target_compile_options(tlsfp PRIVATE -O2 -fvisibility=hidden -Wall)

# 预编译的静态库目录（CI 生成，见 build_prebuilt.sh）
set(TLSFP_PREBUILT "${CMAKE_CURRENT_SOURCE_DIR}/../jniPrebuilt/${ANDROID_ABI}")

if(EXISTS "${TLSFP_PREBUILT}/lib/libcurl-impersonate.a")
    target_include_directories(tlsfp PRIVATE "${TLSFP_PREBUILT}/include")
    # 静态库分组链接（whole-archive 语义由静态库自带，不需要 --whole-archive）
    target_link_libraries(tlsfp
        "${TLSFP_PREBUILT}/lib/libcurl-impersonate.a"
        "${TLSFP_PREBUILT}/lib/libnghttp2.a"
        "${TLSFP_PREBUILT}/lib/libssl.a"
        "${TLSFP_PREBUILT}/lib/libcrypto.a"
        log
        android
        z
    )
    target_compile_definitions(tlsfp PRIVATE TLSFP_HAS_IMPERSONATE=1)
else()
    # 没有预编译库时退化为空实现（Java 侧会自动检测并跳过）
    target_compile_definitions(tlsfp PRIVATE TLSFP_HAS_IMPERSONATE=0)
endif()

find_library(log-lib log)
find_library(android-lib android)
find_library(z-lib z)
target_link_libraries(tlsfp ${log-lib} ${android-lib} ${z-lib})
