#!/usr/bin/env bash
# ============================================================================
# 用 Android NDK 交叉编译 curl-impersonate（Chrome 指纹版 curl）+ BoringSSL
#
# 产物：libs/tlsfp/src/main/jniPrebuilt/<abi>/libcurl-impersonate.a
#        （静态库，链接进 libtlsfp.so）
#
# 来源：
#   curl-impersonate https://github.com/lwthiker/curl-impersonate (MIT)
#   BoringSSL    https://boringssl.googlesource.com/boringssl
#   nghttp2      https://github.com/nghttp2/nghttp2
#   brotli       https://github.com/google/brotli
#
# 用法：build_prebuilt.sh <NDK_PATH> <ABI> <OUT_DIR>
#   NDK_PATH  Android NDK 根目录
#   ABI       arm64-v8a / armeabi-v7a / x86_64
#   OUT_DIR   静态库输出目录
# ============================================================================
set -euo pipefail

NDK="${1:?need NDK path}"
ABI="${2:-arm64-v8a}"
OUT="${3:-$(pwd)/libs/tlsfp/src/main/jniPrebuilt}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
case "$(uname -s)" in
  Darwin) TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64" ;;
esac
[ -d "$TOOLCHAIN" ] || { echo "no toolchain: $TOOLCHAIN"; exit 1; }

# NDK r23+ 用 llvm triplet 而不是 gcc
case "$ABI" in
  arm64-v8a)   TRIPLE="aarch64-linux-android";  MIN_API=21 ;;
  armeabi-v7a) TRIPLE="armv7a-linux-androideabi"; MIN_API=21 ;;
  x86_64)     TRIPLE="x86_64-linux-android";    MIN_API=21 ;;
  *) echo "unsupported abi: $ABI"; exit 1 ;;
esac

export CC="${TOOLCHAIN}/bin/${TRIPLE}${MIN_API}-clang"
export CXX="${TOOLCHAIN}/bin/${TRIPLE}${MIN_API}-clang++"
export AR="${TOOLCHAIN}/bin/llvm-ar"
export RANLIB="${TOOLCHAIN}/bin/llvm-ranlib"
export STRIP="${TOOLCHAIN}/bin/llvm-strip"
export NM="${TOOLCHAIN}/bin/llvm-nm"
export SYSROOT="${TOOLCHAIN}/sysroot"

for t in "$CC" "$CXX" "$AR"; do
  [ -x "$t" ] || { echo "missing tool: $t"; exit 1; }
done

CFLAGS="-fPIC -O2 -DANDROID"
LDFLAGS="-static-libstdc++"

mkdir -p "$WORK" "$OUT/$ABI"

# ---------------------------------------------------------------- BoringSSL
BORING_COMMIT="1b7fdbd9101dedc3e0aa3fcf4ff74eacddb34ecc"
echo "==> fetching boringssl $BORING_COMMIT"
curl -sL "https://github.com/google/boringssl/archive/${BORING_COMMIT}.tar.gz" -o "$WORK/boringssl.tar.gz"
tar xzf "$WORK/boringssl.tar.gz" -C "$WORK"
mv "$WORK/boringssl-${BORING_COMMIT}" "$WORK/boringssl"

# 应用 curl-impersonate 的 BoringSSL patch（定制 cipher 顺序 + ALPS + cert-compression）
CI_PATCHES="https://raw.githubusercontent.com/lwthiker/curl-impersonate/main/chrome/patches"
( cd "$WORK/boringssl"
  for p in $(curl -sL "$CI_PATCHES/" | grep -oE 'boringssl-[a-z0-9-]+\.patch' | sort -u); do
    echo "    patch $p"
    curl -sL "$CI_PATCHES/$p" -o "$p"
    patch -p1 --forward < "$p" || echo "    (patch already applied or skipped)"
  done )

echo "==> building boringssl"
mkdir -p "$WORK/boringssl/build"
# CMake 4.x 对老项目（含 BoringSSL）默认拒绝，需要显式允许旧策略
( cd "$WORK/boringssl/build"
  cmake -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$MIN_API" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POSITION_INDEPENDENT_CODE=on \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DCMAKE_C_FLAGS="$CFLAGS" \
    -DCMAKE_CXX_FLAGS="$CFLAGS" \
    -DCMAKE_ANDROID_ARCH_ABI="$ABI" \
    .. 2>&1 | tail -40
  # cmake 失败时立刻退出，别让 ninja 的噪音掩盖真实错误
  test -f build.ninja || { echo "!! boringssl cmake failed"; exit 1; }
  ninja -j"$(nproc)" ssl crypto 2>&1 | tail -30 )

# curl 需要这个目录结构
mkdir -p "$WORK/boringssl/build/lib"
cp "$WORK/boringssl/build/libssl.a" "$WORK/boringssl/build/lib/libssl.a" 2>/dev/null || true
cp "$WORK/boringssl/build/crypto/libcrypto.a" "$WORK/boringssl/build/lib/libcrypto.a" 2>/dev/null || \
  cp "$WORK/boringssl/build/ssl/libssl.a" "$WORK/boringssl/build/lib/libssl.a" 2>/dev/null || true
cp -R "$WORK/boringssl/include" "$WORK/boringssl/build/include" 2>/dev/null || true

# ---------------------------------------------------------------- nghttp2
NGHTTP2_VERSION="nghttp2-1.56.0"
echo "==> fetching $NGHTTP2_VERSION"
curl -sL "https://github.com/nghttp2/nghttp2/releases/download/v1.56.0/${NGHTTP2_VERSION}.tar.bz2" -o "$WORK/nghttp2.tar.bz2"
tar xjf "$WORK/nghttp2.tar.bz2" -C "$WORK"

echo "==> building nghttp2"
( cd "$WORK/$NGHTTP2_VERSION"
  ./configure --host="$TRIPLE" \
    --prefix="$WORK/nghttp2-installed" \
    --enable-lib-only \
    --with-pic --disable-shared \
    --disable-python-bindings \
    --disable-examples \
    CFLAGS="$CFLAGS" LDFLAGS="$LDFLAGS" 2>&1 | tail -30
  test -f Makefile || { echo "!! nghttp2 configure failed"; exit 1; }
  make -j"$(nproc)" 2>&1 | tail -30
  make install 2>&1 | tail -10
  # 确保头文件在（curl configure 需要 pkg-config 找 nghttp2）
  ls "$WORK/nghttp2-installed/lib/pkgconfig/" 2>/dev/null || true )

# ---------------------------------------------------------------- brotli
BROTLI_VERSION="1.0.9"
echo "==> fetching brotli $BROTLI_VERSION"
curl -sL "https://github.com/google/brotli/archive/refs/tags/v${BROTLI_VERSION}.tar.gz" -o "$WORK/brotli.tar.gz"
tar xzf "$WORK/brotli.tar.gz" -C "$WORK"
mkdir -p "$WORK/brotli-${BROTLI_VERSION}/build"
echo "==> building brotli"
( cd "$WORK/brotli-${BROTLI_VERSION}/build"
  cmake -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$MIN_API" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POSITION_INDEPENDENT_CODE=on \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DCMAKE_INSTALL_PREFIX="$WORK/brotli-${BROTLI_VERSION}/build/installed" \
    -DCMAKE_C_FLAGS="$CFLAGS" \
    -DCMAKE_ANDROID_ARCH_ABI="$ABI" \
    .. 2>&1 | tail -30
  test -f build.ninja || { echo "!! brotli cmake failed"; exit 1; }
  ninja -j"$(nproc)" 2>&1 | tail -20
  # 只装静态库（共享库装到 /usr/local/lib 会权限拒绝，Android 只要 .a）
  DESTDIR="$WORK/brotli-dest" ninja install 2>&1 | tail -5 || true
  # 无论 install 成没成，静态库和头文件都在 build 里，直接用
  mkdir -p "$WORK/brotli-${BROTLI_VERSION}/build/installed/lib" \
           "$WORK/brotli-${BROTLI_VERSION}/build/installed/include"
  cp -f "$WORK/brotli-${BROTLI_VERSION}/build/lib/"libbrotli*.a \
        "$WORK/brotli-${BROTLI_VERSION}/build/installed/lib/" 2>/dev/null || true
  cp -f "$WORK/brotli-${BROTLI_VERSION}/include/brotli/"*.h \
        "$WORK/brotli-${BROTLI_VERSION}/build/installed/include/" 2>/dev/null || true
  mkdir -p "$WORK/brotli-${BROTLI_VERSION}/build/installed/include/brotli"
  cp -f "$WORK/brotli-${BROTLI_VERSION}/include/brotli/"*.h \
        "$WORK/brotli-${BROTLI_VERSION}/build/installed/include/brotli/" 2>/dev/null || true
  ls "$WORK/brotli-${BROTLI_VERSION}/build/installed/lib/" )

# ---------------------------------------------------------------- curl
CURL_VERSION="curl-8.1.1"
echo "==> fetching curl $CURL_VERSION"
curl -sL "https://curl.se/download/${CURL_VERSION}.tar.xz" -o "$WORK/curl.tar.xz"
tar xJf "$WORK/curl.tar.xz" -C "$WORK"

# 应用 curl-impersonate 的 curl patch
echo "==> applying curl patches"
( cd "$WORK/$CURL_VERSION"
  for p in $(curl -sL "$CI_PATCHES/" | grep -oE 'curl-[a-z0-9-]+\.patch' | sort -u); do
    echo "    patch $p"
    curl -sL "$CI_PATCHES/$p" -o "$p"
    patch -p1 --forward < "$p" || echo "    (patch already applied or skipped)"
  done )

echo "==> building curl"
( cd "$WORK/$CURL_VERSION"
  autoreconf -fi 2>&1 | tail -10 || true
  # NDK r23+ 没有 gcc，autoconf 必须显式给 clang（CC/CXX 已在上面导出）
  # brotli: curl 用 pkg-config 找，Android 上没有 .pc 文件 → 直接给库目录
  BROTLI_LIB="$WORK/brotli-${BROTLI_VERSION}/build/installed/lib"
  BROTLI_INC="$WORK/brotli-${BROTLI_VERSION}/build/installed/include"
  ./configure --host="$TRIPLE" \
    --prefix="$WORK/curl-installed" \
    --enable-static --disable-shared \
    --enable-websockets \
    --with-nghttp2="$WORK/nghttp2-installed" \
    --with-brotli="$WORK/brotli-${BROTLI_VERSION}/build/installed" \
    --with-openssl="$WORK/boringssl/build" \
    --without-libpsl --without-libidn2 --without-zlib \
    --without-libssh2 \
    --disable-ldap --disable-ldaps \
    --disable-manual \
    LIBS="-L$BROTLI_LIB -lbrotlienc -lbrotlidec -lbrotlicommon -pthread" \
    CPPFLAGS="-I$BROTLI_INC -I$BROTLI_INC/brotli -I$WORK/boringssl/build/include" \
    LDFLAGS="-L$BROTLI_LIB $LDFLAGS" \
    CFLAGS="$CFLAGS -I$WORK/boringssl/build" \
    2>&1 | tail -50
  test -f Makefile || { echo "!! curl configure failed"; exit 1; }
  make -j"$(nproc)" 2>&1 | tail -40
  make install 2>&1 | tail -10 )

# 收集静态库
echo "==> collecting static libs"
cp "$WORK/curl-installed/lib/libcurl.a" "$WORK/libcurl-impersonate.a"
cp "$WORK/nghttp2-installed/lib/libnghttp2.a" "$WORK/" 2>/dev/null || true
cp "$WORK/brotli-${BROTLI_VERSION}/build/installed/lib/libbrotlidec.a" "$WORK/" 2>/dev/null || true
cp "$WORK/brotli-${BROTLI_VERSION}/build/installed/lib/libbrotlicommon.a" "$WORK/" 2>/dev/null || true
cp "$WORK/brotli-${BROTLI_VERSION}/build/installed/lib/libbrotlienc.a" "$WORK/" 2>/dev/null || true
cp "$WORK/boringssl/build/ssl/libssl.a" "$WORK/" 2>/dev/null || true
cp "$WORK/boringssl/build/crypto/libcrypto.a" "$WORK/" 2>/dev/null || true

# 合并成一个静态库（简化链接）
if command -v llvm-ar >/dev/null 2>&1 || [ -x "$AR" ]; then
  rm -f "$WORK/libcombined.a"
  "$AR" rcs "$WORK/libcombined.a" "$WORK/libcurl-impersonate.a" \
    "$WORK/libnghttp2.a" "$WORK/libbrotlidec.a" "$WORK/libbrotlicommon.a" \
    "$WORK/libbrotlienc.a" "$WORK/libssl.a" "$WORK/libcrypto.a" 2>/dev/null || \
  cp "$WORK/libcurl-impersonate.a" "$WORK/libcombined.a"
fi

"$AR" rcs "$OUT/$ABI/libcurl-impersonate.a" "$WORK/libcombined.a"
echo "==> done: $OUT/$ABI/libcurl-impersonate.a ($(du -h "$OUT/$ABI/libcurl-impersonate.a" | cut -f1))"
