#!/usr/bin/env bash
# Builds whisper.cpp (with ggml's Metal GPU backend) into ios/Vendor/whisper.xcframework
# for iPhone and the iOS simulator. Uses the pinned sources from fetch_whisper.sh.
#
# Needs CMake + Ninja; Android Studio's SDK copy works when nothing else is on PATH.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/android/third_party/whisper.cpp"
OUT="$ROOT/ios/Vendor"
BUILD="$ROOT/ios/build/whisper"
MIN_IOS=17.0

if ! command -v cmake >/dev/null; then
  SDK_CMAKE="$(ls -d "$HOME"/Library/Android/sdk/cmake/*/bin 2>/dev/null | sort | tail -1)"
  [ -n "$SDK_CMAKE" ] || { echo "cmake not found" >&2; exit 1; }
  export PATH="$SDK_CMAKE:$PATH"
fi
[ -f "$SRC/src/whisper.cpp" ] || { echo "Run tools/fetch_whisper.sh first" >&2; exit 1; }

build() {  # $1 = sdk (iphoneos | iphonesimulator)
  local sdk=$1 dir="$BUILD/$1"
  cmake -S "$SRC" -B "$dir" -G Ninja \
    -DCMAKE_SYSTEM_NAME=iOS \
    -DCMAKE_OSX_SYSROOT="$sdk" \
    -DCMAKE_OSX_ARCHITECTURES=arm64 \
    -DCMAKE_OSX_DEPLOYMENT_TARGET=$MIN_IOS \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_FLAGS="-Wno-shorten-64-to-32" \
    -DCMAKE_CXX_FLAGS="-Wno-shorten-64-to-32" \
    -DBUILD_SHARED_LIBS=OFF \
    -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_SERVER=OFF \
    -DGGML_METAL=ON -DGGML_METAL_EMBED_LIBRARY=ON -DGGML_BLAS_DEFAULT=ON \
    -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF >/dev/null
  cmake --build "$dir" --config Release -j"$(sysctl -n hw.ncpu)" >/dev/null
  # One static library per platform holding whisper and every ggml piece.
  libtool -static -o "$dir/libwhisper-all.a" $(find "$dir" -name '*.a' ! -name 'libwhisper-all.a') 2>/dev/null
}

rm -rf "$OUT/whisper.xcframework"
HEADERS="$BUILD/headers"
rm -rf "$HEADERS" && mkdir -p "$HEADERS"
cp "$SRC"/include/whisper.h "$SRC"/ggml/include/*.h "$HEADERS"/
cat > "$HEADERS/module.modulemap" <<'MAP'
module whisper {
    header "whisper.h"
    link "c++"
    link framework "Accelerate"
    link framework "Metal"
    link framework "MetalKit"
    link framework "Foundation"
    export *
}
MAP

for sdk in iphoneos iphonesimulator; do
  echo "Building whisper.cpp for $sdk…"
  build $sdk
done

mkdir -p "$OUT"
xcodebuild -create-xcframework \
  -library "$BUILD/iphoneos/libwhisper-all.a" -headers "$HEADERS" \
  -library "$BUILD/iphonesimulator/libwhisper-all.a" -headers "$HEADERS" \
  -output "$OUT/whisper.xcframework" >/dev/null
echo "Wrote $OUT/whisper.xcframework"
