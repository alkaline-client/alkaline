// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-11-06.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
#extension GL_EXT_buffer_reference : require
#extension GL_GOOGLE_include_directive : require
// A fragment runs only where the box passes the depth test against this frame's first-phase terrain (tested before
// the shader, which writes no depth or color): the section may be seen, so it is stamped visible. Testing before
// writing keeps most fragments to one read.
#include "occlusion_common.glsl"
layout(early_fragment_tests) in;
layout(push_constant) uniform Boxes {
    mat4 viewProjection;
    Origins origins;
    Words visibility;
    uint stamp;
} pc;
layout(location = 0) flat in uint slot;

void main() {
    if (pc.visibility.values[slot] != pc.stamp) {
        pc.visibility.values[slot] = pc.stamp;
    }
}
