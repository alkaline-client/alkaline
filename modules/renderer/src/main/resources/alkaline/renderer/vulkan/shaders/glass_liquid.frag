// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-11-06.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// Liquid Glass: each region is a slab of glass whose rim is a convex squircle bezel. Light from the scene behind
// passes through it once (Snell's law, n = 1.5, rays orthogonal to the screen): over the flat body it goes straight
// through, and across the bezel it bends toward the center, so the rim lenses what lies just inside it. The
// index is spread slightly per channel, for faint dispersion at the rim. The body shows the scene lightly filtered
// with some frost and lifted saturation, legible over anything. A highlight runs along the edge facing the light
// (upper left), a fainter one along the opposite edge, and a soft shadow outside adapts to what is behind: deeper
// over busy content, lighter over plain bright areas. A fading region materializes by modulating the lensing.
// Controls flow like liquid: the UI springs a pointer position and a press amount, and the glass leans toward the
// pointer (stretching from its far side), swells and lenses harder when pressed, and lights up from within where
// it is touched. Hovering energizes it more gently: a soft light under the pointer and a brighter rim, never a
// colored fill. Panels pass none of these and stay still.
layout(set = 0, binding = 0) uniform sampler2D frosted;  // the blur chain's result (quarter size, soft)
layout(set = 1, binding = 0) uniform sampler2D clear;    // its first level (half size, lightly filtered)
layout(push_constant) uniform Glass {
    vec2 screenSize;
    vec2 regionScale;
    float margin;      // the shadow's reach outside the region, framebuffer pixels
} pc;
layout(location = 0) in vec2 pixel;
layout(location = 1) flat in vec4 rect;
layout(location = 2) flat in vec4 radii;
layout(location = 3) flat in vec4 tint;
layout(location = 4) flat in float opacity;
layout(location = 5) flat in vec2 flow;
layout(location = 6) flat in vec2 touched;  // pressed, hovered
layout(location = 0) out vec4 outColor;

const float IOR = 1.5;
const float DISPERSION = 0.012;      // index spread between the red and blue rays
const float FROST = 0.6;             // share of the soft blur over the lightly filtered scene
const float SATURATION = 1.25;
const vec2 LIGHT = vec2(-0.5, -0.8660254);  // toward the light: up and to the left, 60 degrees above horizontal
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

vec2 center;
vec2 halfSize;
vec4 cornerRadii;
vec2 sampleMin;  // the scene behind is blurred only under the region's resting rectangle (plus a little)
vec2 sampleMax;

float shape(vec2 p) {
    vec2 rel = p - center;
    vec2 s = step(0.0, rel);
    vec2 pair = mix(vec2(cornerRadii.x, cornerRadii.w), vec2(cornerRadii.y, cornerRadii.z), s.x);
    float cr = min(mix(pair.x, pair.y, s.y), min(halfSize.x, halfSize.y));
    vec2 q = abs(rel) - halfSize + cr;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - cr;
}

vec3 behind(sampler2D image, vec2 at) {
    return texture(image, clamp(at, sampleMin, sampleMax) / pc.screenSize).rgb;
}

vec3 srgbToLinear(vec3 c) {
    return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), greaterThan(c, vec3(0.04045)));
}

// Where a ray through the bezel meets the scene, relative to the pixel: it enters a surface with normal n and
// travels the glass's height there before reaching the backdrop.
vec2 refracted(vec3 n, float ior, float height) {
    vec3 ray = refract(vec3(0.0, 0.0, -1.0), n, 1.0 / ior);
    return ray.xy / max(-ray.z, 0.25) * height;
}

void main() {
    float press = touched.x;
    float hover = touched.y;
    center = (rect.xy + rect.zw) * 0.5;
    halfSize = (rect.zw - rect.xy) * 0.5;
    sampleMin = rect.xy + 1.0;
    sampleMax = rect.zw - 1.0;
    float scale = min(pc.regionScale.x, pc.regionScale.y);
    vec2 resting = center;
    // Flow: lean toward the pointer, anchored on the far side, and swell under a press.
    vec2 lean = clamp(flow, -1.0, 1.0) * vec2(4.0, 2.0) * scale;
    center += lean * 0.5;
    halfSize = halfSize * (1.0 + 0.05 * press) + abs(lean) * 0.5;
    cornerRadii = radii;
    float d = shape(pixel);
    // The scene behind is only blurred under the regions, so read it at the nearest point well inside.
    vec2 inner = center + clamp(pixel - center, -halfSize + 2.0, halfSize - 2.0);

    // Shadow: offset down a little, deeper over detailed content than over a plain bright backdrop.
    float shadowAlpha = 0.0;
    if (d > -1.0 && pc.margin > 1.0) {
        vec3 soft = behind(frosted, inner);
        float detail = length(behind(clear, inner) - soft);
        float strength = clamp(mix(0.20, 0.08, dot(soft, LUMA)) + detail * 0.35, 0.05, 0.30);
        float reach = pc.margin;
        float s = max(shape(pixel - vec2(0.0, reach * 0.18)), 0.0);
        shadowAlpha = strength * exp(-3.0 * s / reach) * (1.0 - smoothstep(reach * 0.7, reach, d)) * opacity;
    }
    float coverage = clamp(0.5 - d, 0.0, 1.0);
    if (coverage <= 0.0) {
        if (shadowAlpha <= 0.0) {
            discard;
        }
        outColor = vec4(0.0, 0.0, 0.0, shadowAlpha);
        return;
    }

    // Larger glass is thicker: a wider bezel lenses more, up to a limit, and scatters light more softly.
    float bezel = clamp(min(halfSize.x, halfSize.y) * 0.45, 5.0 * scale, 22.0 * scale);
    float frost = mix(FROST, 0.8, smoothstep(40.0 * scale, 240.0 * scale, min(halfSize.x, halfSize.y)));
    float x = clamp(-d / bezel, 0.0, 1.0);  // 0 at the rim, 1 where the flat body begins
    float u = 1.0 - x;
    float u4 = u * u * u * u;
    float height = pow(max(1.0 - u4, 0.0), 0.25);  // the convex squircle profile
    float slope = min(u * u * u * pow(max(1.0 - u4, 1e-4), -0.75), 6.0);
    vec2 e = vec2(0.5, 0.0);
    vec2 gradient = vec2(shape(pixel + e.xy) - shape(pixel - e.xy), shape(pixel + e.yx) - shape(pixel - e.yx));
    vec2 outward = dot(gradient, gradient) > 1e-8 ? normalize(gradient) : vec2(0.0, -1.0);
    vec3 normal = normalize(vec3(outward * slope, 1.0));
    float lens = smoothstep(0.0, 1.0, opacity);  // materializing modulates the bending, not only the alpha
    float thickness = bezel * 1.1 * height * lens * (1.0 + 0.35 * press);

    vec3 color;
    if (x < 1.0) {
        vec2 red = pixel + refracted(normal, IOR - DISPERSION, thickness);
        vec2 green = pixel + refracted(normal, IOR, thickness);
        vec2 blue = pixel + refracted(normal, IOR + DISPERSION, thickness);
        color = vec3(mix(behind(clear, red).r, behind(frosted, red).r, frost),
                     mix(behind(clear, green).g, behind(frosted, green).g, frost),
                     mix(behind(clear, blue).b, behind(frosted, blue).b, frost));
    } else {
        color = mix(behind(clear, pixel), behind(frosted, pixel), frost);
    }
    float luma = dot(color, LUMA);
    color = max(mix(vec3(luma), color, SATURATION), 0.0);
    color = mix(color, srgbToLinear(tint.rgb), tint.a);

    // Highlights: a thin line along the rim, brightest where it faces the light, fainter on the far side where
    // light leaves the glass, and a broad sheen over the lit part of the bezel.
    float facing = dot(outward, LIGHT);
    float rim = 1.0 - smoothstep(0.0, 1.6 * scale, -d);
    float specular = rim * (0.85 * pow(max(facing, 0.0), 3.0) + 0.35 * pow(max(-facing, 0.0), 3.0) + 0.03);
    float sheen = u * u * 0.10 * max(facing, 0.0);
    // Glass under the pointer lights up from within: softly while hovered, then brighter, spreading from the
    // pointer as a press deepens. Its rim catches more light too.
    specular *= 1.0 + 0.8 * hover;
    vec2 touch = resting + clamp(flow, -1.0, 1.0) * (rect.zw - rect.xy) * 0.5;
    float spread = mix(0.6, 1.1, press) * max(halfSize.x, halfSize.y);
    vec2 toTouch = (pixel - touch) / spread;
    float glow = max(press * 0.32, hover * 0.10) * exp(-dot(toTouch, toTouch) * 2.0);
    color = min(color + (specular + sheen) * lens + glow, 1.0);

    float glassAlpha = coverage * opacity;
    float alpha = glassAlpha + shadowAlpha * (1.0 - glassAlpha);
    outColor = vec4(color * glassAlpha / max(alpha, 1e-4), alpha);
}
