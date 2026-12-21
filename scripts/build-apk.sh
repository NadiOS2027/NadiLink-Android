#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [ -f "$ROOT_DIR/VERSION" ]; then
  export NADI_UNIFIED_VERSION="$(tr -d '[:space:]' < "$ROOT_DIR/VERSION")"
fi
RUST_DIR="$ROOT_DIR/rust"
ANDROID_DIR="$ROOT_DIR/android"
JNILIBS_DIR="$ANDROID_DIR/app/src/main/jniLibs"
ABIS="${NADI_LINK_ABIS:-arm64-v8a}"

echo "[1/4] Running Rust workspace unit tests..."
cargo test --manifest-path "$RUST_DIR/Cargo.toml" --workspace

echo "[2/4] Compiling libnadi_link_jni.so ($ABIS)..."
mkdir -p "$JNILIBS_DIR"
NDK_ARGS=()
for abi in $ABIS; do
  NDK_ARGS+=(-t "$abi")
done

(
  cd "$RUST_DIR"
  cargo ndk "${NDK_ARGS[@]}" --platform 31 -o "$JNILIBS_DIR" build --release -p nadi-link-jni
)

echo "[3/4] Running Android JUnit tests..."
(
  cd "$ANDROID_DIR"
  ./gradlew testDebugUnitTest --no-daemon
)

echo "[4/4] Building Debug APK..."
(
  cd "$ANDROID_DIR"
  ./gradlew assembleDebug --no-daemon
)

APK_PATH="$ANDROID_DIR/app/build/outputs/apk/debug/app-debug.apk"
echo "Done: $APK_PATH"
