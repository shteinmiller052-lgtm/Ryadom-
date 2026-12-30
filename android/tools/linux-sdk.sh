#!/usr/bin/env bash
# Готовит Matrix SDK той же версии под Linux, чтобы проверять ядро приложения без телефона.
# Первый запуск занимает несколько минут и требует Rust, clang и cmake.
# Дальше: RYADOM_LINUX_SDK=<папка> ./gradlew :e2e:installDist
set -euo pipefail
out=${1:?папка для результата}; mkdir -p "$out"; out=$(cd "$out" && pwd)
version=2026.12.22 commit=0b5a3e131fd3ea1ab707f39b9e39266ac6842e96
sum=8c5edfad7ad42875afb79f9561f0a9a47e90bf05db7afc6a297ccee0055e367a
src=${RUST_SDK_DIR:-$out/rust-sdk}
if [[ ! -f $src/target/debug/libmatrix_sdk_ffi.so ]]; then
  git init -q "$src"; git -C "$src" fetch -q --depth 1 https://github.com/matrix-org/matrix-rust-sdk $commit; git -C "$src" checkout -q FETCH_HEAD
  (cd "$src" && CARGO_PROFILE_DEV_DEBUG=0 cargo build -p matrix-sdk-ffi --features sentry,experimental-x509-identity-verification) # как в сборке для Android
fi
curl -fsSL -o "$out/sdk.aar" https://repo1.maven.org/maven2/org/matrix/rustcomponents/sdk-android/$version/sdk-android-$version.aar
echo "$sum  $out/sdk.aar" | sha256sum -c -
unzip -qoj "$out/sdk.aar" classes.jar -d "$out"
cp "$src/target/debug/libmatrix_sdk_ffi.so" "$out/"
echo "$out"
