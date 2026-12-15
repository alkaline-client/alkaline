// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-12-15.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
#extension GL_EXT_buffer_reference : require
// Single-pass dual-layer enchantment glint for two SOURCE_SQUARED layers sharing one glint texture.
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Instances { uvec4 records[]; };
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Matrices { vec4 rows[]; };
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer DualGlintParams {
    vec4 matrix0;
    vec4 scroll0;
    vec4 tint0;
    vec4 matrix1;
    vec4 scroll1;
    vec4 tint1;
};
layout(push_constant) uniform Scene {
    mat4 viewProjection;
    Instances instances;
    Matrices matrices;
    DualGlintParams params;
} scene;
layout(location = 0) in vec3 inPosition;
layout(location = 1) in vec2 inUv;
layout(location = 2) in vec4 inNormal;
layout(location = 3) in uint inPart;
layout(location = 0) out vec2 pattern0;
layout(location = 1) out vec2 pattern1;
layout(location = 2) flat out vec3 light;
layout(location = 3) out vec2 uv;
layout(location = 4) flat out float alpha;

const float SPRITE_SPAN = 16.0 / 512.0;

void main() {
    uvec4 record = scene.instances.records[gl_InstanceIndex];
    uvec4 header = floatBitsToUint(scene.matrices.rows[record.x]);
    bool shown = ((inPart < 32u ? header.x >> inPart : header.y >> (inPart - 32u)) & 1u) != 0u;
    if (!shown) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        pattern0 = vec2(0.0);
        pattern1 = vec2(0.0);
        light = vec3(0.0);
        uv = inUv;
        alpha = 0.0;
        return;
    }
    uint base = header.z + inPart * 3u;
    vec4 local = vec4(inPosition, 1.0);
    vec3 world = vec3(dot(scene.matrices.rows[base], local), dot(scene.matrices.rows[base + 1u], local),
            dot(scene.matrices.rows[base + 2u], local));
    gl_Position = scene.viewProjection * vec4(world, 1.0);
    uint flags = uint(scene.params.tint0.w);
    vec2 coordinate = (flags & 2u) != 0u ? inUv : vec2(inPosition.x, 1.0 - inPosition.y) * SPRITE_SPAN;
    float instanceTime = uintBitsToFloat(record.y);
    vec2 offset0 = scene.params.scroll0.xy + instanceTime * scene.params.scroll0.zw;
    vec2 offset1 = scene.params.scroll1.xy + instanceTime * scene.params.scroll1.zw;
    pattern0 = mat2(scene.params.matrix0.xy, scene.params.matrix0.zw) * (coordinate + offset0);
    pattern1 = mat2(scene.params.matrix1.xy, scene.params.matrix1.zw) * (coordinate + offset1);
    light = unpackUnorm4x8(record.w).rgb;
    uv = inUv;
    alpha = unpackUnorm4x8(record.z).a;
}
