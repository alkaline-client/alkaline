// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-11-06.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
#extension GL_EXT_buffer_reference : require
#extension GL_GOOGLE_include_directive : require
// One box per drawn section (instance = draw slot), 36 vertices, no vertex buffer: the section's 16-block cube grown
// by a block on every side, so geometry that overhangs the section (offset plants, fences) stays inside it.
#include "occlusion_common.glsl"
layout(push_constant) uniform Boxes {
    mat4 viewProjection;
    Origins origins;
    Words visibility;
    uint stamp;
} pc;
layout(location = 0) flat out uint slot;

// Corners as bits (x | y << 1 | z << 2), two triangles per face; winding does not matter, culling is off.
const uint CORNERS[36] = uint[36](
        0u, 2u, 6u, 0u, 6u, 4u,  1u, 5u, 7u, 1u, 7u, 3u,   // -x, +x
        0u, 4u, 5u, 0u, 5u, 1u,  2u, 3u, 7u, 2u, 7u, 6u,   // -y, +y
        0u, 1u, 3u, 0u, 3u, 2u,  4u, 6u, 7u, 4u, 7u, 5u);  // -z, +z

void main() {
    vec4 origin = pc.origins.values[gl_InstanceIndex];
    uint corner = CORNERS[gl_VertexIndex];
    vec3 offset = vec3(float(corner & 1u), float((corner >> 1) & 1u), float(corner >> 2)) * 18.0 - 1.0;
    slot = floatBitsToUint(origin.w) & 0x7FFFFFFFu;
    gl_Position = pc.viewProjection * vec4(origin.xyz + offset, 1.0);
}
