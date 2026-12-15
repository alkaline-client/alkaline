// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-12-11.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// Precomputes spherical atmospheric optical depths (Rayleigh, Mie, Ozone Chappuis) from any altitude and solar
// zenith angle out to the top of the atmosphere (256x64 RGBA16_FLOAT, baked once at startup).
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;

const float R = 1.0 / 0.032; // matches atmosphere shell radius 1.032 * planetRadius
const float THICK = 1.0;
const float HR = 0.22;
const float HM = 0.08;

float raySphereExit(vec3 o, vec3 d, float radius) {
    float b = dot(o, d);
    float c = dot(o, o) - radius * radius;
    float h = max(b * b - c, 0.0);
    return -b + sqrt(h);
}

void main() {
    float cosZenith = mix(-0.32, 1.0, uv.x);
    float sinZenith = sqrt(max(1.0 - cosZenith * cosZenith, 0.0));
    float altFrac = uv.y * uv.y;
    float h0 = altFrac * THICK;

    vec3 origin = vec3(0.0, R + h0, 0.0);
    vec3 dir = vec3(sinZenith, cosZenith, 0.0);

    // Smooth horizon occlusion near the planet's limb so twilight rays fade organically.
    float b = dot(origin, dir);
    float c = dot(origin, origin) - R * R;
    float disc = b * b - c;
    float occluded = (b < 0.0 && disc > 0.0) ? smoothstep(0.0, 0.08, sqrt(disc)) : 0.0;
    float shadowMask = 1.0 - occluded;

    float tExit = raySphereExit(origin, dir, R + THICK);
    const int STEPS = 24;
    float dt = tExit / float(STEPS);
    float odR = 0.0;
    float odM = 0.0;
    float odO3 = 0.0;
    for (int i = 0; i < STEPS; i++) {
        vec3 p = origin + dir * (dt * (float(i) + 0.5));
        float alt = max(length(p) - R, 0.0);
        odR += exp(-alt / HR) * dt;
        odM += exp(-alt / HM) * dt;
        odO3 += exp(-pow((alt - 0.42) / 0.18, 2.0)) * dt;
    }
    outColor = vec4(odR, odM, odO3, shadowMask);
}
