#!/bin/sh
# Make the x86_64 Android SDK usable on this ARM64 Linux host without a root
# binfmt_misc registration. Every ELF tool in the NDK and build-tools is kept
# as <name>.real and <name> becomes a wrapper that runs it under qemu-user.
#
# The clang driver additionally cannot spawn its own jobs under qemu's
# execve interception once there is more than one job, so its wrapper asks
# the driver for the job list with -### and replays the jobs on the host,
# wrapping x86_64 ELF executables in qemu. Script wrappers (ld.lld, ...) run
# natively on the host.
#
# Idempotent: shell-script entries and missing files are skipped; rerun after
# an SDK update to re-wrap freshly installed binaries.
set -eu

qemu="${QEMU_X86_64:-/usr/bin/qemu-x86_64-static}"
sysroot="${QEMU_SYSROOT:-$HOME/.local/share/remote-build/sysroot-amd64}"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
[ -x "$qemu" ] || { echo "qemu not found: $qemu" >&2; exit 1; }
[ -d "$sysroot" ] || { echo "sysroot not found: $sysroot" >&2; exit 1; }

is_elf() {
    [ -f "$1" ] && [ "$(head -c 4 "$1" 2>/dev/null)" = "$(printf '\177ELF')" ]
}

# Plain wrapper: run <name>.real under qemu, keeping the guest argv[0] at the
# wrapper name so tools resolve sibling binaries against this directory.
# -0 keeps the guest argv[0] at the wrapper name; some tools (lld) pick their
# target from argv[0] and would otherwise see the ".real" suffix.
wrap() {
    dir="$1"; shift
    for name in "$@"; do
        bin="$dir/$name"
        if is_elf "$bin"; then
            mv "$bin" "$bin.real"
        elif [ ! -f "$bin.real" ] || ! is_elf "$bin.real"; then
            continue # missing, not a wrapper of ours, or already wrapped
        fi
        # A stale <name>.real that is not the real binary (symlink or script)
        # would shadow the wrapper chain; replace it.
        [ -e "$bin.real" ] && ! is_elf "$bin.real" && rm "$bin.real"
        # If the binary was a symlink, pin <name>.real to a real ELF so the
        # wrapper chain never resolves back into another wrapper script.
        if [ -L "$bin.real" ]; then
            tgt="$(readlink -f "$bin.real")"
            if is_elf "$tgt"; then
                rm "$bin.real"
                ln "$tgt" "$bin.real" 2>/dev/null || cp "$tgt" "$bin.real"
            fi
        fi
        cat > "$bin" <<EOF
#!/bin/sh
exec $qemu -L $sysroot -0 "\$(dirname "\$0")/$name" "\$(dirname "\$0")/$name.real" "\$@"
EOF
        chmod +x "$bin"
        echo "wrapped $bin"
    done
}

# Clang wrapper: replay the driver's -### job list on the host.
wrap_clang() {
    dir="$1"
    for name in clang clang++; do
        bin="$dir/$name"
        real="$dir/$name.real"
        if [ ! -f "$real" ] && is_elf "$bin"; then
            mv "$bin" "$real"
        fi
        if [ -L "$real" ]; then
            tgt="$(readlink -f "$real")"
            if is_elf "$tgt"; then
                rm "$real"
                ln "$tgt" "$real" 2>/dev/null || cp "$tgt" "$real"
            fi
        fi
        [ -f "$real" ] || { echo "missing real binary for $name: $real" >&2; continue; }
        cat > "$bin" <<'EOF'
#!/bin/sh
# ARM64 Linux host: run the x86_64 clang driver under qemu-user. The driver
# cannot spawn several jobs through qemu's execve interception, so ask it for
# its job list with -### and replay the jobs on the host; x86_64 ELF
# executables run under qemu, script wrappers run natively.
# Regenerate with tools/qemu-toolchain.sh.
d=$(dirname "$0")
qemu=__QEMU__
sysroot=__SYSROOT__
real="$d/clang-21.real"
case "$(basename "$0")" in
    clang++) extra="--driver-mode=g++" ;;
    *) extra="" ;;
esac

is_elf() {
    [ -f "$1" ] && [ "$(head -c 4 "$1" 2>/dev/null)" = "$(printf '\177ELF')" ]
}

tmp=$(mktemp "${TMPDIR:-/tmp}/qemu-clang.XXXXXX") || exit 1
trap 'rm -f "$tmp" "$tmp.jobs"' EXIT HUP INT TERM

"$qemu" -L "$sysroot" "$real" -### $extra "$@" >"$tmp" 2>&1
rc=$?
if [ "$rc" -ne 0 ]; then
    cat "$tmp" >&2
    exit "$rc"
fi
grep '^ "' "$tmp" > "$tmp.jobs" || true
if [ ! -s "$tmp.jobs" ]; then
    cat "$tmp" # e.g. --version output; no jobs to replay
    exit 0
fi

status=0
exec 3< "$tmp.jobs"
while IFS= read -r line <&3; do
    exe=$(printf '%s' "$line" | sed 's/^ "\([^"]*\)".*/\1/')
    args=$(printf '%s' "$line" | sed 's/^ "[^"]*"//')
    if is_elf "$exe"; then
        eval "\"$qemu\" \"-L\" \"$sysroot\" \"$exe\"$args" || { status=$?; break; }
    else
        eval "$line" || { status=$?; break; }
    fi
done
exec 3<&-
exit "$status"
EOF
        sed -i "s|__QEMU__|$qemu|; s|__SYSROOT__|$sysroot|" "$bin"
        chmod +x "$bin"
        echo "wrote clang replay wrapper $bin"
    done
}

ndk="$sdk/ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin"
wrap "$ndk" clang++ clang-21 ld ld.lld lld ld64.lld lld-link \
    llvm-strip llvm-objcopy llvm-ar llvm-ranlib llvm-objdump llvm-nm llvm-readelf
wrap_clang "$ndk"
wrap "$sdk/build-tools/37.0.0" zipalign aapt aidl split-select dexdump \
    bcc_compat llvm-rs-cc
