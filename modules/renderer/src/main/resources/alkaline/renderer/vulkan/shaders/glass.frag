// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-10-16, revised 2026-12-11.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// Frosted backdrop: the blurred scene inside an antialiased per-corner rounded rectangle, lifted slightly and tinted.
layout(set = 0, binding = 0) uniform sampler2D blurred;
layout(push_constant) uniform Glass {
    vec2 screenSize;
    vec2 regionScale;
} pc;
layout(location = 0) in vec2 pixel;
layout(location = 1) flat in vec4 rect;
layout(location = 2) flat in vec4 radii;
layout(location = 3) flat in vec4 tint;
layout(location = 4) flat in float opacity;
layout(location = 0) out vec4 outColor;

float roundedRectDistance(vec2 p, vec4 r, vec4 r4) {
    vec2 center = (r.xy + r.zw) * 0.5;
    vec2 halfSize = (r.zw - r.xy) * 0.5;
    vec2 rel = p - center;
    vec2 s = step(0.0, rel);
    vec2 pair = mix(vec2(r4.x, r4.w), vec2(r4.y, r4.z), s.x);
    float cornerRadius = min(mix(pair.x, pair.y, s.y), min(halfSize.x, halfSize.y));
    vec2 q = abs(rel) - halfSize + cornerRadius;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - cornerRadius;
}

vec3 srgbToLinear(vec3 c) {
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), greaterThan(c, vec3(0.04045)));
}

void main() {
    float dist = roundedRectDistance(pixel, rect, radii);
    float coverage = clamp(0.5 - dist, 0.0, 1.0);
    if (coverage <= 0.0) {
        discard;
    }
    vec3 backdrop = texture(blurred, gl_FragCoord.xy / pc.screenSize).rgb;
    float luma = dot(backdrop, vec3(0.2126, 0.7152, 0.0722));
    backdrop = mix(vec3(luma), backdrop, 1.15);
    backdrop = mix(backdrop, srgbToLinear(tint.rgb), tint.a);
    float rim = 1.0 - smoothstep(0.0, 1.5 * min(pc.regionScale.x, pc.regionScale.y), -dist);
    backdrop = min(backdrop + rim * 0.06, 1.0);
    outColor = vec4(backdrop, coverage * opacity);
}
