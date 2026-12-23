#!/bin/sh
# On this Linux ARM64 host, the SDK's x86_64 aapt2 needs a local QEMU sysroot.
# Other hosts use the normal Gradle wrapper. No user-level files are modified.
set -eu
cd "$(dirname "$0")/.."
if [ -z "${JAVA_HOME:-}" ] && [ -x "$HOME/.jdks/jdk-21.0.13.1+2/bin/java" ]; then
    export JAVA_HOME="$HOME/.jdks/jdk-21.0.13.1+2"
fi
if [ -z "${ANDROID_HOME:-}" ]; then
    export ANDROID_HOME="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
fi
if [ "$(uname -sm)" = 'Linux aarch64' ] && command -v qemu-x86_64 >/dev/null &&
   [ -x "$ANDROID_HOME/build-tools/37.0.0/aapt2.real" ] &&
   [ -d "$HOME/.local/share/remote-build/sysroot-amd64" ]; then
    mkdir -p .gradle/local-tools
    tool="$PWD/.gradle/local-tools/aapt2"
    printf '%s\n' '#!/bin/sh' 'exec qemu-x86_64 -L "$HOME/.local/share/remote-build/sysroot-amd64" "$ANDROID_HOME/build-tools/37.0.0/aapt2.real" "$@"' > "$tool"
    chmod +x "$tool"
    set -- "-Pandroid.aapt2FromMavenOverride=$tool" "$@"
fi
exec ./gradlew "$@"
