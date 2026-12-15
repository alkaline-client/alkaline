// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-12-15.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
#extension GL_EXT_buffer_reference : require
// Combines two vanilla SOURCE_SQUARED glint layers in one fragment pass over DODGE (ONE + ONE) blending.
layout(set = 0, binding = 0) uniform sampler2D glintTexture;
layout(set = 1, binding = 0) uniform sampler2D modelTexture;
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
    uvec2 instances;
    uvec2 matrices;
    DualGlintParams params;
} scene;
layout(location = 0) in vec2 pattern0;
layout(location = 1) in vec2 pattern1;
layout(location = 2) flat in vec3 light;
layout(location = 3) in vec2 uv;
layout(location = 4) flat in float alpha;
layout(location = 0) out vec4 outColor;

vec3 toLinear(vec3 c) {
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), greaterThan(c, vec3(0.04045)));
}

void main() {
    if (texture(modelTexture, uv).a * alpha <= 0.1) {
        discard;
    }
    vec3 c0 = texture(glintTexture, pattern0).rgb * scene.params.tint0.rgb * light;
    vec3 c1 = texture(glintTexture, pattern1).rgb * scene.params.tint1.rgb * light;
    uint flags = uint(scene.params.tint0.w);
    vec3 sum;
    if ((flags & 1u) != 0u) {
        sum = toLinear(min(vec3(1.0), c0 * c0)) + toLinear(min(vec3(1.0), c1 * c1));
    } else {
        sum = min(vec3(1.0), c0 * c0 + c1 * c1);
    }
    outColor = vec4(sum, 1.0);
}
