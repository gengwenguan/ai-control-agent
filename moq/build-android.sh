#!/bin/sh
set -eu
python3 "$(dirname "$0")/prepare-deps.py"

case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo "MoQ Android build requires macOS or Linux" >&2; exit 1 ;;
esac
toolchain="$1/ndk/28.2.13676358/toolchains/llvm/prebuilt/$host/bin"
target="$2"
output="$3"
export CC_aarch64_linux_android="$toolchain/aarch64-linux-android22-clang"
export AR_aarch64_linux_android="$toolchain/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android"
cargo +1.95.0 build --locked --release --target aarch64-linux-android --target-dir "$target"
mkdir -p "$(dirname "$output")"
cp "$target/aarch64-linux-android/release/libai_control_moq.so" "$output"
