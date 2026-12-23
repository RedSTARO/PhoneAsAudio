#!/bin/sh
# Run on Linux. No device, root, or running Android system needed.
set -eu
cd "$(dirname "$0")/../.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdk" ] && [ -f local.properties ]; then
    sdk=$(sed -n 's/^sdk\.dir=//p' local.properties)
fi
ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${sdk:-$HOME/Android/Sdk}/ndk/29.0.14206865}}
clang="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
mkdir -p build/native-tests
export TMPDIR="$PWD/build/native-tests"
case $(uname -m) in
    x86_64) target=x86_64 ;;
    aarch64|arm64) target=aarch64 ;;
    *) echo 'Expected Linux x86_64 or arm64' >&2; exit 2 ;;
esac
for test in gadget_test stream_test pcm_test; do
    "$clang" --target="$target-linux-android29" -std=c17 -O2 -Wall -Wextra -Werror \
        -static -Wl,--threads=1 "tests/native/$test.c" -o "build/native-tests/$test"
    "build/native-tests/$test"
done
