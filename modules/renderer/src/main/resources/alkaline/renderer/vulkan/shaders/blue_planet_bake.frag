// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-10-16, updated 2026-12-11.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// Bakes the Blue Planet targets in strips (Earth surface+clouds, Earth aux, and Moon) so mipmaps stay
// isolated per map and no single draw stalls the GPU watchdog:
//   mode 0 (2048x1024): rgb = sqrt(linear albedo), a = multi-layer cloud coverage
//   mode 1 (1024x512):  r = terrain elevation, g = coast/detail, b = city lights, a = surfaceType (0..0.48 ocean, 0.5 land, 1 ice)
//   mode 2 (512x256):   r = sqrt(moon albedo), g = moon height
layout(push_constant) uniform Bake {
    float seed;
    int mode;
} pc;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;

const float PI = 3.14159265359;

float hash31(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973) + pc.seed);
    p += dot(p, p.yxz + 33.33);
    return fract((p.x + p.y) * p.z);
}

vec3 hash33(vec3 p) {
    return vec3(hash31(p), hash31(p + 17.3), hash31(p - 31.7));
}

float noise3(vec3 p) {
    vec3 cell = floor(p);
    vec3 f = fract(p);
    vec3 w = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    return mix(mix(mix(hash31(cell), hash31(cell + vec3(1, 0, 0)), w.x),
                   mix(hash31(cell + vec3(0, 1, 0)), hash31(cell + vec3(1, 1, 0)), w.x), w.y),
               mix(mix(hash31(cell + vec3(0, 0, 1)), hash31(cell + vec3(1, 0, 1)), w.x),
                   mix(hash31(cell + vec3(0, 1, 1)), hash31(cell + vec3(1, 1, 1)), w.x), w.y), w.z);
}

float fbm(vec3 p, int octaves) {
    float sum = 0.0;
    float amplitude = 0.5;
    float total = 0.0;
    for (int i = 0; i < octaves; i++) {
        sum += amplitude * noise3(p);
        total += amplitude;
        p = p * 2.03 + vec3(17.1, -9.3, 4.7);
        amplitude *= 0.5;
    }
    return sum / total;
}

float ridged(vec3 p, int octaves) {
    float sum = 0.0;
    float amplitude = 0.5;
    for (int i = 0; i < octaves; i++) {
        float n = 1.0 - abs(noise3(p) * 2.0 - 1.0);
        sum += amplitude * n * n;
        p = p * 2.11 + vec3(-5.3, 12.9, 3.1);
        amplitude *= 0.5;
    }
    return sum;
}

/** Distance to the nearest jittered feature point: bright clusters for city lights. */
float cells(vec3 p) {
    vec3 cell = floor(p);
    float nearest = 8.0;
    for (int z = -1; z <= 1; z++) {
        for (int y = -1; y <= 1; y++) {
            for (int x = -1; x <= 1; x++) {
                vec3 c = cell + vec3(x, y, z);
                vec3 point = c + hash33(c);
                nearest = min(nearest, length(point - p));
            }
        }
    }
    return nearest;
}

vec3 rotateAround(vec3 p, vec3 axis, float angle) {
    float c = cos(angle);
    float s = sin(angle);
    return p * c + cross(axis, p) * s + axis * dot(axis, p) * (1.0 - c);
}

vec3 cyclones(vec3 n) {
    vec3 centers[4] = vec3[](normalize(vec3(0.6, 0.45, 0.65)), normalize(vec3(-0.7, -0.5, 0.4)),
                             normalize(vec3(0.2, 0.62, -0.75)), normalize(vec3(-0.3, -0.35, -0.88)));
    float spin[4] = float[](1.0, -1.0, 1.0, -1.0);
    for (int i = 0; i < 4; i++) {
        float d = acos(clamp(dot(n, centers[i]), -1.0, 1.0));
        float twist = spin[i] * 5.2 * exp(-d * d * 55.0);
        n = rotateAround(n, centers[i], twist);
    }
    return n;
}

struct Terrain {
    float continent;
    float land;
    float elevation;
    float temperature;
    float moisture;
    float coast;
};

Terrain terrain(vec3 n) {
    vec3 warp = vec3(fbm(n * 1.5, 5), fbm(n * 1.5 + 5.2, 5), fbm(n * 1.5 - 3.1, 5)) - 0.5;
    float continent = fbm(n * 1.8 + warp * 1.5, 8);
    float land = smoothstep(0.514, 0.522, continent);
    float above = clamp((continent - 0.517) / 0.12, 0.0, 1.0);
    float mountains = ridged(n * 5.2 + warp * 2.1, 6) * smoothstep(0.528, 0.62, continent);
    float elevation = clamp(above * 0.52 + mountains * 0.58, 0.0, 1.0) * land;
    float latitude = abs(n.y);
    float temperature = 1.0 - latitude * 1.18 - elevation * 0.58 + (fbm(n * 3.0 + 11.0, 4) - 0.5) * 0.34;
    float moisture = fbm(n * 2.4 + 7.3, 5) + 0.22 * exp(-pow(latitude / 0.16, 2.0))
            - 0.40 * exp(-pow((latitude - 0.44) / 0.12, 2.0));
    float coast = 1.0 - smoothstep(0.0, 0.045, abs(continent - 0.517));
    return Terrain(continent, land, elevation, temperature, moisture, coast);
}

float iceMask(vec3 n, Terrain t) {
    float seaIce = smoothstep(0.84, 0.91, abs(n.y) + (fbm(n * 9.0, 3) - 0.5) * 0.09);
    float landIce = t.land * smoothstep(0.11, 0.01, t.temperature);
    float peakSnow = t.land * smoothstep(0.68, 0.88, t.elevation + (fbm(n * 18.0, 3) - 0.5) * 0.15);
    return max(max(seaIce, landIce), peakSnow);
}

vec3 surfaceColor(vec3 n, Terrain t, float ice) {
    float depth = clamp((0.517 - t.continent) * 6.5, 0.0, 1.0);
    float shelf = smoothstep(0.0, 0.22, 0.517 - t.continent);
    vec3 abyss = vec3(0.002, 0.009, 0.036);
    vec3 deep = vec3(0.005, 0.022, 0.068);
    vec3 shallow = vec3(0.014, 0.088, 0.125);
    vec3 ocean = mix(shallow, mix(deep, abyss, smoothstep(0.25, 0.85, depth)), shelf);

    vec3 desert = vec3(0.38, 0.27, 0.15);
    vec3 steppe = vec3(0.17, 0.16, 0.07);
    vec3 forest = vec3(0.024, 0.068, 0.020);
    vec3 jungle = vec3(0.014, 0.046, 0.016);
    vec3 tundra = vec3(0.095, 0.100, 0.075);
    vec3 rock = vec3(0.16, 0.135, 0.11);
    float wet = smoothstep(0.36, 0.62, t.moisture);
    vec3 warm = mix(desert, mix(steppe, jungle, smoothstep(0.54, 0.74, t.moisture)), wet);
    vec3 cool = mix(steppe, forest, wet);
    vec3 ground = mix(mix(tundra, cool, smoothstep(0.15, 0.35, t.temperature)), warm,
                      smoothstep(0.45, 0.70, t.temperature));
    ground = mix(ground, rock, smoothstep(0.44, 0.78, t.elevation));
    ground *= 0.78 + 0.44 * fbm(n * 38.0, 4);

    vec3 snowTint = mix(vec3(0.76, 0.82, 0.88), vec3(0.90, 0.93, 0.96), t.land);
    vec3 color = mix(ocean, ground, t.land);
    return mix(color, snowTint, ice);
}

float cloudCoverage(vec3 n) {
    vec3 swirled = cyclones(n);
    vec3 stretch = vec3(swirled.x, swirled.y * 1.9, swirled.z);
    vec3 warp = vec3(fbm(stretch * 2.1 + 3.0, 4), fbm(stretch * 2.1 - 7.0, 4), fbm(stretch * 2.1 + 13.0, 4)) - 0.5;
    float field = fbm(stretch * 2.6 + warp * 2.2, 7);
    float latitude = abs(n.y);
    float bands = 0.62 + 0.24 * exp(-pow(n.y / 0.11, 2.0)) + 0.22 * exp(-pow((latitude - 0.68) / 0.14, 2.0))
            - 0.20 * exp(-pow((latitude - 0.38) / 0.10, 2.0));
    float detail = fbm(swirled * 24.0, 4);
    float wispy = ridged(stretch * 7.5 + warp * 1.4, 3) * 0.16;
    float coverage = smoothstep(0.42, 0.73, field * bands + (detail - 0.5) * 0.18 + wispy + 0.10);
    return coverage * coverage * (3.0 - 2.0 * coverage);
}

void craters(vec3 p, float density, float depth, inout float height, inout float albedo) {
    vec3 cell = floor(p);
    for (int z = -1; z <= 1; z++) {
        for (int y = -1; y <= 1; y++) {
            for (int x = -1; x <= 1; x++) {
                vec3 c = cell + vec3(x, y, z);
                vec3 h = hash33(c + 41.0);
                if (h.x > density) {
                    continue;
                }
                float radius = 0.18 + 0.32 * h.y * h.y;
                float d = length(c + hash33(c) - p) / radius;
                if (d < 1.6) {
                    float bowl = d < 1.0 ? (d * d - 1.0) : 0.0;
                    float rim = exp(-pow((d - 1.0) / 0.16, 2.0));
                    height += (bowl * 0.9 + rim * 0.35) * depth;
                    albedo += (rim * 0.05 + (1.0 - smoothstep(1.0, 1.6, d)) * 0.03) * h.z;
                }
            }
        }
    }
}

vec4 moonSurface(vec3 n) {
    float near = smoothstep(-0.3, 0.8, n.z + n.y * 0.2 - n.x * 0.25);
    float mare = smoothstep(0.46, 0.60, fbm(n * 1.7 + 3.0, 6) + near * 0.16 - 0.06);
    float albedo = mix(0.155, 0.082, mare) * (0.88 + 0.24 * fbm(n * 12.0, 4));
    float height = -mare * 0.25 + (fbm(n * 6.0, 5) - 0.5) * 0.4 * (1.0 - mare);
    float density = mix(0.55, 0.22, mare);
    craters(n * 7.0, density * 0.6, 0.55, height, albedo);
    craters(n * 18.0, density, 0.22, height, albedo);
    craters(n * 45.0, density, 0.09, height, albedo);
    vec3 center = normalize(vec3(-0.12, -0.62, 0.78));
    float distanceToCenter = acos(clamp(dot(n, center), -1.0, 1.0));
    vec3 tangent = normalize(cross(center, vec3(0.0, 1.0, 0.0)));
    vec3 side = cross(center, tangent);
    vec3 onPlane = n - center * dot(n, center);
    float angle = atan(dot(onPlane, side), dot(onPlane, tangent));
    float rays = pow(noise3(vec3(angle * 7.0, 0.0, 3.0)) * noise3(vec3(angle * 23.0, 5.0, 1.0)), 1.4);
    albedo += rays * 0.22 * exp(-distanceToCenter * 2.6) * smoothstep(0.03, 0.08, distanceToCenter);
    return vec4(sqrt(clamp(albedo, 0.015, 0.45)), clamp(height * 0.5 + 0.5, 0.0, 1.0), 0.0, 1.0);
}

void main() {
    float longitude = (uv.x - 0.5) * 2.0 * PI;
    float latitude = (0.5 - uv.y) * PI;
    vec3 n = vec3(cos(latitude) * sin(longitude), sin(latitude), cos(latitude) * cos(longitude));
    if (pc.mode == 2) {
        outColor = moonSurface(n);
        return;
    }
    Terrain t = terrain(n);
    float ice = iceMask(n, t);
    if (pc.mode == 0) {
        vec3 albedo = surfaceColor(n, t, ice);
        // Gamma-2.0 encoding preserves dark ocean and forest tonal steps in 8-bit UNORM.
        outColor = vec4(sqrt(clamp(albedo, 0.0, 1.0)), cloudCoverage(n));
        return;
    }
    // Mode 1: smooth scalar elevation (sampled with 2 filtered taps at runtime to avoid 2x2 quad blocking).
    float habitable = t.land * (1.0 - ice) * smoothstep(0.22, 0.55, t.temperature) * smoothstep(0.28, 0.50, t.moisture)
            * (1.0 - smoothstep(0.45, 0.78, t.elevation));
    float lights = 0.0;
    if (habitable > 0.02) {
        float region = smoothstep(0.32, 0.68, fbm(n * 8.5 + 2.0, 4));
        float population = habitable * (0.30 + 0.70 * t.coast) * region;
        if (population > 0.03) {
            vec3 cityWarp = vec3(fbm(n * 32.0 + 1.3, 3), fbm(n * 32.0 - 4.7, 3), fbm(n * 32.0 + 8.1, 3)) - 0.5;
            vec3 cn = n + cityWarp * 0.025;
            float metro = 1.0 - smoothstep(0.0, 0.34, cells(cn * 135.0));
            float towns = 1.0 - smoothstep(0.0, 0.22, cells(cn * 380.0));
            float dust = smoothstep(0.18, 0.52, 1.0 - cells(cn * 52.0));
            lights = clamp(population * (metro * 0.90 + towns * 0.65 + dust * 0.25) * 1.35, 0.0, 1.0);
        }
    }
    // Pack ocean (0.0), land (0.5), and ice (1.0) into alpha so one RGBA8 channel carries both masks.
    float surfaceType = mix(mix(0.0, 0.5, t.land), 1.0, ice);
    outColor = vec4(t.elevation, t.coast, lights, surfaceType);
}
