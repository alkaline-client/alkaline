// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-10-16, revised 2026-11-06.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
#extension GL_EXT_buffer_reference : require
// Expands one particle record (ParticleSystem.writeRecords) into a camera-facing quad (4-vertex strip). The records
// change only when the particles do, at most once per tick; everything that moves between ticks happens here:
// interpolation, the size curve over the particle's life, and the lightmap of this frame.
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Lightmap { uint texels[256]; };
layout(push_constant) uniform Scene {
    mat4 viewProjection;
    vec4 right;    // xyz: camera right in world space; w: partial tick
    vec4 up;       // xyz: camera up; w: 1 when output must be linearized
    vec4 offset;   // xyz: the records' origin minus the camera; w: 1 when the lightmap is set
    Lightmap lightmap; // 0xRRGGBB per sky * 16 + block; read only when offset.w is 1
} scene;
layout(location = 0) in vec3 inPrevious;
layout(location = 1) in vec3 inMotion;
layout(location = 2) in float inSize;
layout(location = 3) in uint inAges;   // age (low 16 bits), lifetime (high)
layout(location = 4) in vec2 inUvMin;
layout(location = 5) in vec2 inUvMax;
layout(location = 6) in uint inColor;  // rgba8, unlit
layout(location = 7) in uint inPacked; // layer (20 bits), light (8), size curve (2), lightmap applies (1)
layout(location = 0) out vec2 uv;
layout(location = 1) out vec4 color;
layout(location = 2) flat out uint layer;

// ParticleType.SizeCurve, in its declaration order.
float curve(uint kind, float life) {
    if (kind == 1u) {
        return min(1.0, max(0.0, life * 32.0));
    }
    if (kind == 2u) {
        return 1.0 - life * life * 0.5;
    }
    if (kind == 3u) {
        float remaining = 1.0 - min(1.0, life);
        return 1.0 - (1.0 - remaining) * (1.0 - remaining);
    }
    return 1.0;
}

void main() {
    float partialTick = scene.right.w;
    float life = (float(inAges & 0xFFFFu) + partialTick) / float(inAges >> 16);
    // A particle at or below zero size draws nothing: its quad collapses to a point.
    float halfSize = max(inSize * curve((inPacked >> 28) & 3u, life), 0.0);
    vec2 corner = vec2((gl_VertexIndex & 2) != 0 ? 1.0 : -1.0, (gl_VertexIndex & 1) != 0 ? 1.0 : -1.0);
    vec3 center = inPrevious + inMotion * partialTick + scene.offset.xyz;
    vec3 world = center + (corner.x * scene.right.xyz + corner.y * scene.up.xyz) * halfSize;
    gl_Position = scene.viewProjection * vec4(world, 1.0);
    uv = vec2(corner.x > 0.0 ? inUvMax.x : inUvMin.x, corner.y > 0.0 ? inUvMin.y : inUvMax.y);
    uint rgba = inColor;
    if ((inPacked & (1u << 30)) != 0u && scene.offset.w != 0.0) {
        uint light = (inPacked >> 20) & 0xFFu;
        uint rgb = scene.lightmap.texels[(light >> 4) * 16u + (light & 15u)];
        // Channel by channel with integer truncation, as the CPU lit particles before.
        uint red = (rgba & 0xFFu) * ((rgb >> 16) & 0xFFu) / 255u;
        uint green = ((rgba >> 8) & 0xFFu) * ((rgb >> 8) & 0xFFu) / 255u;
        uint blue = ((rgba >> 16) & 0xFFu) * (rgb & 0xFFu) / 255u;
        rgba = red | green << 8 | blue << 16 | (rgba & 0xFF000000u);
    }
    color = unpackUnorm4x8(rgba);
    layer = inPacked & 0xFFFFFu;
}
