#!/usr/bin/env bash
# Собирает Matrix Rust SDK той же версии под Linux, чтобы проверять ядро приложения без Mac.
# Первый запуск занимает около 10 минут и требует Rust, clang и cmake.
set -euo pipefail
out=${1:?папка для результата}; mkdir -p "$out"; out=$(cd "$out" && pwd)
version=26.12.22 commit=0b5a3e131fd3ea1ab707f39b9e39266ac6842e96
repo=https://github.com/element-hq/matrix-rust-components-swift
src=${RUST_SDK_DIR:-$out/rust-sdk}
if [[ ! -f $src/target/debug/libmatrix_sdk_ffi.so ]]; then
  git init -q "$src"; git -C "$src" fetch -q --depth 1 https://github.com/matrix-org/matrix-rust-sdk $commit; git -C "$src" checkout -q FETCH_HEAD
  (cd "$src" && cargo build -p matrix-sdk-ffi --features sentry)
fi
[[ -d $out/swift ]] || git clone -q -c advice.detachedHead=false --depth 1 -b $version $repo "$out/swift"
[[ -f $out/ffi.zip ]] || curl -fsSL -o "$out/ffi.zip" $repo/releases/download/$version/MatrixSDKFFI.xcframework.zip
pkg=$out/matrix-rust-components-swift; mkdir -p "$pkg/Sources/MatrixSDKFFI" "$pkg/lib"
cp -r "$out/swift/Sources/MatrixRustSDK" "$pkg/Sources/"
unzip -qoj "$out/ffi.zip" 'MatrixSDKFFI.xcframework/ios-arm64/Headers/*.h' 'MatrixSDKFFI.xcframework/ios-arm64/Headers/*/*.h' -d "$pkg/Sources/MatrixSDKFFI" 2>/dev/null || true
{ echo 'module MatrixSDKFFI {'; for h in "$pkg"/Sources/MatrixSDKFFI/*.h; do echo "  header \"$(basename "$h")\""; done
  echo '  export *'; echo '  link "matrix_sdk_ffi"'; echo '}'; } > "$pkg/Sources/MatrixSDKFFI/module.modulemap"
cp "$src/target/debug/libmatrix_sdk_ffi.so" "$pkg/lib/"
cat > "$pkg/Package.swift" <<'P'
// swift-tools-version:5.9
import PackageDescription
let package = Package(name: "matrix-rust-components-swift", products: [.library(name: "MatrixRustSDK", targets: ["MatrixRustSDK"])], targets: [
    .systemLibrary(name: "MatrixSDKFFI"),
    .target(name: "MatrixRustSDK", dependencies: ["MatrixSDKFFI"]),
])
P
echo "$pkg"
