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

# curl 需要这个目录结构（见 https://everything.curl.dev/source/build/tls/boringssl）
# curl 的 --with-openssl 指向的目录必须有 include/ 和 lib/libssl.a + lib/libcrypto.a
mkdir -p "$WORK/boringssl/build/lib"
# BoringSSL 的实际产物位置（不同版本目录不同，两个都找）
SSL_A="$(find "$WORK/boringssl/build" -name 'libssl.a' | head -n1)"
CRYPTO_A="$(find "$WORK/boringssl/build" -name 'libcrypto.a' | head -n1)"
if [ -z "$SSL_A" ] || [ -z "$CRYPTO_A" ]; then
  echo "!! boringssl libs not found:"; find "$WORK/boringssl/build" -name '*.a' | head -10; exit 1
fi
cp "$SSL_A" "$WORK/boringssl/build/lib/libssl.a"
cp "$CRYPTO_A" "$WORK/boringssl/build/lib/libcrypto.a"
cp -R "$WORK/boringssl/include" "$WORK/boringssl/build/include" 2>/dev/null || true
ls "$WORK/boringssl/build/lib/"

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

# brotli 不再编译：curl-impersonate 的 brotli 只用于 Accept-Encoding: br，
# 我们不解 br（OkHttp 自动 gzip），去掉可省一大步构建且不影响 TLS 指纹。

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
  ./configure --host="$TRIPLE" \
    --prefix="$WORK/curl-installed" \
    --enable-static --disable-shared \
    --enable-websockets \
    --with-nghttp2="$WORK/nghttp2-installed" \
    --without-brotli \
    --with-openssl="$WORK/boringssl/build" \
    --with-openssl-opt="-I$WORK/boringssl/build/include" \
    --without-libpsl --without-libidn2 --without-zlib \
    --without-libssh2 \
    --disable-ldap --disable-ldaps \
    --disable-manual \
    LIBS="-pthread" \
    CPPFLAGS="-I$WORK/boringssl/build/include" \
    CFLAGS="$CFLAGS -I$WORK/boringssl/build" \
    2>&1 | tail -50
  test -f Makefile || { echo "!! curl configure failed"; exit 1; }
  make -j"$(nproc)" 2>&1 | tail -40
  make install 2>&1 | tail -10 )

# 收集静态库
echo "==> collecting static libs"
cp "$WORK/curl-installed/lib/libcurl.a" "$WORK/libcurl-impersonate.a"
cp "$WORK/nghttp2-installed/lib/libnghttp2.a" "$WORK/" 2>/dev/null || true
cp "$WORK/boringssl/build/ssl/libssl.a" "$WORK/" 2>/dev/null || true
cp "$WORK/boringssl/build/crypto/libcrypto.a" "$WORK/" 2>/dev/null || true

# 合并成一个静态库：必须解出各库的 .o 成员再统一打包。
# 直接 ar rcs 嵌套 .a 会让链接器报 "archive member is neither ET_REL nor LLVM bitcode"。
mkdir -p "$WORK/merge"
rm -rf "$WORK/merge" && mkdir -p "$WORK/merge"
for lib in "$WORK/libcurl-impersonate.a" "$WORK/libnghttp2.a" "$WORK/libssl.a" "$WORK/libcrypto.a"; do
  [ -f "$lib" ] || continue
  ex="$WORK/merge/ex_$(basename "$lib" .a)"
  rm -rf "$ex" && mkdir -p "$ex"
  ( cd "$ex" && "$AR" x "$lib" 2>/dev/null || true )
  find "$ex" -name '*.o' -exec cp -f {} "$WORK/merge/" \; 2>/dev/null || true
done
rm -f "$WORK/libcombined.a"
( cd "$WORK/merge" && "$AR" rcs "$WORK/libcombined.a" ./*.o 2>/dev/null || true )
[ -f "$WORK/libcombined.a" ] || cp "$WORK/libcurl-impersonate.a" "$WORK/libcombined.a"

"$AR" rcs "$OUT/$ABI/libcurl-impersonate.a" "$WORK/libcombined.a"

# curl 头文件（JNI 编译需要 curl/curl.h）
mkdir -p "$OUT/$ABI/include/curl"
cp -f "$WORK/$CURL_VERSION/include/curl/"*.h "$OUT/$ABI/include/curl/" 2>/dev/null || true
# BoringSSL 头文件（curl.h 需要 openssl 相关类型）
# 正确结构： include/openssl/*.h （curl 的 time.h 会 #include <openssl/base.h>）
mkdir -p "$OUT/$ABI/include/openssl"
cp -f "$WORK/boringssl/include/openssl/"*.h "$OUT/$ABI/include/openssl/" 2>/dev/null || true

echo "==> done: $OUT/$ABI/libcurl-impersonate.a ($(du -h "$OUT/$ABI/libcurl-impersonate.a" | cut -f1))"
echo "==> headers: $(ls "$OUT/$ABI/include/curl/" 2>/dev/null | wc -l) curl headers, $(ls "$OUT/$ABI/include/openssl/"*.h 2>/dev/null | wc -l) openssl headers"
