#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
API_LEVEL="${ANDROID_NATIVE_API_LEVEL:-28}"
LLAMA_SRC="${LLAMA_CPP_DIR:-/tmp/mrtt-llama-cpp}"

if [[ -z "$NDK_DIR" && -n "${ANDROID_SDK_ROOT:-}" ]]; then
  NDK_DIR="$(find "$ANDROID_SDK_ROOT/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -n1 || true)"
fi

if [[ -z "$NDK_DIR" ]]; then
  echo "WARNING: Android NDK not found; skipping native llama-server build." >&2
  exit 0
fi

if ! command -v cmake >/dev/null 2>&1; then
  echo "WARNING: cmake not found; skipping native llama-server build." >&2
  exit 0
fi

if [[ ! -d "$LLAMA_SRC/.git" ]]; then
  echo "Cloning ggml-org/llama.cpp..."
  git clone --depth 1 https://github.com/ggml-org/llama.cpp.git "$LLAMA_SRC"
fi

TOOLCHAIN="$NDK_DIR/build/cmake/android.toolchain.cmake"
STRIP="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

read -r -a target_abis <<< "${LLAMA_TARGET_ABIS:-arm64-v8a x86_64}"

for abi in "${target_abis[@]}"; do
  case "$abi" in
    arm64-v8a|x86_64) ;;
    *)
      echo "Skipping llama-server for $abi (64-bit ABI recommended for GGUF)"
      continue
      ;;
  esac
  BUILD_DIR="/tmp/mrtt-llama-build-$abi"
  OUT_DIR="$ROOT_DIR/app/src/main/jniLibs/$abi"
  mkdir -p "$OUT_DIR"
  echo "Building llama-server for $abi..."
  cmake -S "$LLAMA_SRC" -B "$BUILD_DIR" \
    -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" \
    -DANDROID_ABI="$abi" \
    -DANDROID_PLATFORM="android-${API_LEVEL}" \
    -DCMAKE_BUILD_TYPE=Release \
    -DBUILD_SHARED_LIBS=OFF \
    -DLLAMA_CURL=OFF \
    -DLLAMA_BUILD_TESTS=OFF \
    -DLLAMA_BUILD_EXAMPLES=OFF \
    -DLLAMA_BUILD_SERVER=ON \
    -DLLAMA_BUILD_TOOLS=ON \
    -DGGML_OPENMP=OFF \
    -DGGML_LLAMAFILE=OFF \
    -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384"
  cmake --build "$BUILD_DIR" --target llama-server -j "$(nproc)"
  BIN="$(find "$BUILD_DIR/bin" -name llama-server -type f | head -n1)"
  if [[ -z "$BIN" || ! -f "$BIN" ]]; then
    echo "ERROR: llama-server binary not produced for $abi" >&2
    exit 1
  fi
  cp "$BIN" "$OUT_DIR/libllama_server.so"
  if [[ -x "$STRIP" ]]; then
    "$STRIP" "$OUT_DIR/libllama_server.so" || true
  fi
  chmod 0755 "$OUT_DIR/libllama_server.so"
  ls -lh "$OUT_DIR/libllama_server.so"
done
