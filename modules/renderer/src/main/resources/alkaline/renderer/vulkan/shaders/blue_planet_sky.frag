// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-12-11.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// Deep space pass for Blue Planet: crisp pixel-sized blackbody stars, dithered Milky Way dust lane,
// real-ephemeris planets, and the Moon at today's lunar phase. Early-outs inside Earth's opaque inner disk.
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_buffer_reference_uvec2 : require
layout(set = 0, binding = 0) uniform sampler2D moonMap;
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer PlanetList {
    vec4 items[4]; // xyz: unit direction, w: brightness
};
layout(push_constant) uniform SkyPush {
    vec4 sun;        // xyz: unit sun direction, w: time
    vec4 view;       // x: aspect, y: tan(half vertical fov), z: 1 / height, w: reveal
    vec4 earth;      // xyz: center, w: radius
    vec4 moonCenter; // xyz: Moon center direction, w: moonPhase
    vec4 moonRight;  // xyz: Moon tangent right, w: earthshine
    vec4 moonUp;     // xyz: Moon tangent up, w: unused
    vec4 moonLight;  // xyz: light direction in Moon frame, w: unused
    uvec2 planetsAddr;
} pc;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;

const float PI = 3.14159265359;
const vec2 MOON_NDC = vec2(-0.62, -0.46);
const float MOON_RADIUS = 0.040;
const float EXPOSURE = 1.15;

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float hash31(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.x + p.y) * p.z);
}

float noise3(vec3 p) {
    vec3 cell = floor(p);
    vec3 f = fract(p);
    vec3 w = f * f * (3.0 - 2.0 * f);
    return mix(mix(mix(hash31(cell), hash31(cell + vec3(1, 0, 0)), w.x),
                   mix(hash31(cell + vec3(0, 1, 0)), hash31(cell + vec3(1, 1, 0)), w.x), w.y),
               mix(mix(hash31(cell + vec3(0, 0, 1)), hash31(cell + vec3(1, 0, 1)), w.x),
                   mix(hash31(cell + vec3(0, 1, 1)), hash31(cell + vec3(1, 1, 1)), w.x), w.y), w.z);
}

float ign(vec2 fragCoord) {
    return fract(52.9829189 * fract(dot(fragCoord, vec2(0.06711056, 0.00583715))));
}

vec2 equirect(vec3 n) {
    return vec2(atan(n.x, n.z) / (2.0 * PI) + 0.5, 0.5 - asin(clamp(n.y, -1.0, 1.0)) / PI);
}

vec3 starfield(vec3 direction, vec2 eq, float pixelAngle) {
    vec3 color = vec3(0.0);
    for (int layer = 0; layer < 2; layer++) {
        float scale = layer == 0 ? 440.0 : 980.0;
        vec2 grid = eq * vec2(scale * 2.0, scale);
        vec2 cell = floor(grid);
        float present = hash21(cell + float(layer) * 91.7);
        if (present > (layer == 0 ? 0.986 : 0.976)) {
            vec2 center = cell + 0.25 + 0.5 * vec2(hash21(cell + 3.1), hash21(cell + 7.7));
            vec2 delta = grid - center;
            // Convert cell-space delta to screen pixels so stars stay razor-sharp at every resolution.
            float cosLat = max(sqrt(max(1.0 - direction.y * direction.y, 0.0)), 0.15);
            vec2 angDelta = delta * vec2(PI * cosLat / scale, PI / scale);
            float distPx = length(angDelta) / max(pixelAngle, 1e-5);
            float mag = pow(hash21(cell + 11.3), 7.0) * (layer == 0 ? 2.4 : 0.45) + 0.025;
            float temp = hash21(cell + 2.0);
            vec3 tint = mix(vec3(0.65, 0.78, 1.0), mix(vec3(1.0, 0.98, 0.94), vec3(1.0, 0.78, 0.55), temp), temp);
            color += tint * mag * (exp(-distPx * distPx * 2.1) + 0.03 * exp(-distPx * 0.55));
        }
    }
    vec3 bandNormal = normalize(vec3(0.35, 0.88, 0.28));
    float band = exp(-pow(dot(direction, bandNormal) * 3.5, 2.0));
    float dust = noise3(direction * 8.5) * 0.58 + noise3(direction * 22.0) * 0.42;
    float rift = smoothstep(0.38, 0.65, noise3(direction * 14.0 + 4.2));
    color += vec3(0.011, 0.013, 0.023) * band * (0.45 + 0.65 * dust) * (1.0 - 0.45 * rift);
    return color;
}

vec4 moon(vec3 direction, float pixelAngle) {
    vec3 center = pc.moonCenter.xyz;
    float along = dot(direction, center);
    vec3 offset = direction - center * along;
    float distanceToCenter = length(offset) / max(along, 1e-4);
    float coverage = clamp((MOON_RADIUS - distanceToCenter) / pixelAngle + 0.5, 0.0, 1.0);
    if (coverage <= 0.0) {
        return vec4(0.0);
    }
    vec2 disk = vec2(dot(offset, pc.moonRight.xyz), dot(offset, pc.moonUp.xyz)) / max(along, 1e-4) / MOON_RADIUS;
    float r2 = min(dot(disk, disk), 1.0);
    vec3 local = vec3(disk, sqrt(1.0 - r2));
    vec2 e = equirect(local);
    vec2 sampleUv = vec2(clamp(e.x, 1.0 / 512.0, 1.0 - 1.0 / 512.0), clamp(e.y, 1.0 / 256.0, 1.0 - 1.0 / 256.0));
    vec4 surface = texture(moonMap, sampleUv);

    float texelX = 1.0 / 512.0;
    float texelY = 1.0 / 256.0;
    float dEast = texture(moonMap, sampleUv + vec2(texelX, 0.0)).g - texture(moonMap, sampleUv - vec2(texelX, 0.0)).g;
    float dNorth = texture(moonMap, sampleUv - vec2(0.0, texelY)).g - texture(moonMap, sampleUv + vec2(0.0, texelY)).g;
    float cl = max(length(local.xz), 1e-3);
    vec3 east = vec3(local.z, 0.0, -local.x) / cl;
    vec3 north = vec3(-local.y * local.x / cl, cl, -local.y * local.z / cl);
    vec3 bumped = normalize(local - (east * dEast + north * dNorth) * 4.5);

    vec3 light = pc.moonLight.xyz;
    float incidence = max(dot(bumped, light), 0.0) * smoothstep(-0.02, 0.07, dot(local, light));
    float emission = max(local.z, 0.0);
    float albedo = surface.r * surface.r;
    vec3 lit = vec3(1.0, 0.98, 0.94) * albedo * 2.2 * incidence / max(incidence + emission, 1e-3);
    float earthshine = pc.moonRight.w;
    vec3 ashen = vec3(0.42, 0.56, 0.82) * albedo * 0.14 * earthshine * max(local.z * 0.6 + 0.4, 0.0);
    return vec4(lit + ashen, coverage);
}

vec3 planets(vec3 direction, float pixelAngle) {
    const vec3 tints[4] = vec3[](vec3(1.0, 0.97, 0.90), vec3(1.0, 0.56, 0.34), vec3(1.0, 0.93, 0.80),
                                 vec3(1.0, 0.88, 0.66));
    PlanetList list = PlanetList(pc.planetsAddr);
    vec3 color = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        vec4 item = list.items[i];
        if (dot(direction, item.xyz) > 0.999) {
            float angle = length(direction - item.xyz) / max(pixelAngle, 1e-5);
            color += tints[i] * item.w * (exp(-angle * angle * 1.3) + 0.05 * exp(-angle * 0.6));
        }
    }
    return color;
}

vec3 tonemap(vec3 color) {
    color *= EXPOSURE;
    return clamp((color * (2.51 * color + 0.03)) / (color * (2.43 * color + 0.59) + 0.14), 0.0, 1.0);
}

void main() {
    vec2 ndc = vec2(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0);
    vec3 direction = normalize(vec3(ndc.x * pc.view.x * pc.view.y, ndc.y * pc.view.y, -1.0));
    float reveal = pc.view.w;

    // Early-out behind Earth's opaque inner disk once revealed so star/Moon work is skipped there.
    if (reveal > 0.999) {
        vec3 oc = -pc.earth.xyz;
        float b = dot(oc, direction);
        float innerR = pc.earth.w * 0.992;
        if (b < 0.0 && (b * b - (dot(oc, oc) - innerR * innerR)) > 0.0) {
            outColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
        }
    }

    float pixelAngle = 2.0 * pc.view.y * pc.view.z;
    vec2 eq = equirect(direction);
    vec3 color = starfield(direction, eq, pixelAngle) + planets(direction, pixelAngle);
    vec4 moonColor = moon(direction, pixelAngle);
    color = mix(color, moonColor.rgb, moonColor.a * reveal);
    vec3 mapped = tonemap(color) + (ign(gl_FragCoord.xy) - 0.5) / 255.0;
    outColor = vec4(clamp(mapped, 0.0, 1.0), 1.0);
}
