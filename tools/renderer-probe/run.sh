#!/usr/bin/env bash
# Compiles and runs the renderer probe against the project's already-built classes, without Gradle.
#
#   tools/renderer-probe/run.sh <mode> [radius]
#   modes: walk | gamma | track | trackbuf | models | copies | fill      radius: chunks, default 12
#
# PROBE_SHADERS=A  terrain fragment shader without the lightmap's sRGB decode
# PROBE_SHADERS=B  A, and the terrain vertex shader without the vertex color's sRGB decode
# (timing only: the picture is wrong; compare the GPU time of "fill" with and without). Needs glslc.
#
# Linux only (it picks the linux LWJGL natives). Build the classes first: ./gradlew :modules:renderer:classes
# It opens a window; results are one machine's numbers, so record GPU, driver, OS and resolution with them.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
out="$here/build"

classpath=""
for entry in modules/renderer/build/classes/java/main modules/renderer/build/classes/kotlin/main \
        modules/renderer/build/resources/main modules/platform/build/classes/java/main \
        modules/platform/build/resources/main modules/config/build/classes/java/main; do
    if [ ! -d "$root/$entry" ]; then
        echo "Missing $entry: run ./gradlew :modules:renderer:classes first." >&2
        exit 1
    fi
    classpath="$classpath:$root/$entry"
done
for jar in lwjgl-3.4.3.jar lwjgl-3.4.3-natives-linux.jar lwjgl-sdl-3.4.3.jar lwjgl-sdl-3.4.3-natives-linux.jar \
        lwjgl-vulkan-3.4.3.jar fastutil-core-8.5.19.jar; do
    found="$(find "$cache" -name "$jar" -print -quit 2>/dev/null || true)"
    if [ -z "$found" ]; then
        echo "Missing $jar in the Gradle cache ($cache): build the project once so Gradle downloads it." >&2
        exit 1
    fi
    classpath="$classpath:$found"
done

mkdir -p "$out/classes"
javac -d "$out/classes" -cp "${classpath#:}" "$here/src/probe/Probe.java"

# Shader variants shadow the packaged SPIR-V by coming first on the classpath; the project's files stay as they are.
shadow=""
if [ -n "${PROBE_SHADERS:-}" ]; then
    shaders="$root/modules/renderer/src/main/resources/alkaline/renderer/vulkan/shaders"
    work="$out/glsl"
    packaged="$out/shadow/alkaline/renderer/vulkan/shaders"
    rm -rf "$work" "$out/shadow"
    mkdir -p "$work" "$packaged"
    cp "$shaders/world_common.glsl" "$work/"
    variant() { # <shader> <stage> <text to find> <replacement>
        if ! grep -qF "$3" "$shaders/$1"; then
            echo "$1 no longer contains '$3': update the variant in run.sh." >&2
            exit 1
        fi
        sed "s/$(printf '%s' "$3" | sed 's/[][\.*^$/]/\\&/g')/$4/" "$shaders/$1" > "$work/$1"
        glslc --target-env=vulkan1.3 "-fshader-stage=$2" -o "$work/$1.spv" "$work/$1"
        base64 -w 76 "$work/$1.spv" > "$packaged/$1.spv.base64"
    }
    case "$PROBE_SHADERS" in
        A|B) variant world_opaque.frag frag 'srgbToLinear(lightmap(light))' 'lightmap(light)' ;;
        *) echo "PROBE_SHADERS is A or B." >&2; exit 1 ;;
    esac
    if [ "$PROBE_SHADERS" = B ]; then
        variant world.vert vert 'srgbToLinear(unpackUnorm4x8(packed.w).rgb)' 'unpackUnorm4x8(packed.w).rgb'
    fi
    shadow="$out/shadow:"
    echo "shader variant $PROBE_SHADERS"
fi

exec java -Xmx384m --enable-native-access=ALL-UNNAMED -cp "$shadow$out/classes$classpath" probe.Probe "$@"
