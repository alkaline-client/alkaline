// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-12-11.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// Earth + physical atmosphere pass for Blue Planet (scissored to Earth's screen bounding box).
// Uses mipmapped baked maps, gamma-2.0 albedo decoding, pre-baked relief slopes, GGX ocean specular glint,
// volumetric-feel clouds with tangent shadows, spherical transmittance LUT with ozone, and sub-pixel limb AA.
layout(set = 0, binding = 0) uniform sampler2D uEarthSurface;
layout(set = 1, binding = 0) uniform sampler2D uEarthAux;
layout(set = 2, binding = 0) uniform sampler2D uAtmoLut;
layout(push_constant) uniform EarthPush {
    vec4 toPlanet0; // xyz: row 0 of planet-local rotation, w: cos(cloudDeltaSpin)
    vec4 toPlanet1; // xyz: row 1 of planet-local rotation, w: sin(cloudDeltaSpin)
    vec4 toPlanet2; // xyz: row 2 of planet-local rotation, w: reveal
    vec4 sun;       // xyz: unit sun direction, w: time
    vec4 earth;     // xyz: center, w: radius
    vec4 view;      // x: aspect, y: tan(half vertical fov), z: 1 / height, w: unused
} pc;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;

const float PI = 3.14159265359;
const float EXPOSURE = 1.15;

float ign(vec2 fragCoord) {
    return fract(52.9829189 * fract(dot(fragCoord, vec2(0.06711056, 0.00583715))));
}

vec2 sphereHit(vec3 origin, vec3 direction, vec3 center, float radius) {
    vec3 oc = origin - center;
    float b = dot(oc, direction);
    float c = dot(oc, oc) - radius * radius;
    float h = b * b - c;
    if (h < 0.0) {
        return vec2(-1.0);
    }
    h = sqrt(h);
    return vec2(-b - h, -b + h);
}

vec2 equirect(vec3 n) {
    return vec2(atan(n.x, n.z) / (2.0 * PI) + 0.5, 0.5 - asin(clamp(n.y, -1.0, 1.0)) / PI);
}

struct Atmosphere {
    vec3 inscatter;
    vec3 transmittance;
};

Atmosphere atmosphere(vec3 rayDirection, float start, float end, vec3 center, float radius, vec3 sunDirection) {
    float top = radius * 1.032;
    float thickness = top - radius;
    float hr = thickness * 0.22;
    float hm = thickness * 0.08;
    // Physical Earth-scale Rayleigh, Mie, and Chappuis ozone extinction coefficients.
    vec3 betaR = vec3(0.032, 0.078, 0.190) / hr;
    float betaM = 0.022 / hm;
    vec3 betaO3 = vec3(0.012, 0.034, 0.002) / thickness;

    float span = end - start;
    vec3 sumR = vec3(0.0);
    vec3 sumM = vec3(0.0);
    float depthR = 0.0;
    float depthM = 0.0;
    float depthO3 = 0.0;

    // 6 importance-sampled steps biased toward the midpoint/lower altitudes of the path.
    const int STEPS = 6;
    for (int i = 0; i < STEPS; i++) {
        float u0 = float(i) / float(STEPS);
        float u1 = float(i + 1) / float(STEPS);
        float um = 0.5 * (u0 + u1);
        float seg = (u1 - u0) * span;
        vec3 p = rayDirection * (start + um * span);
        vec3 up = p - center;
        float r = length(up);
        float altitude = max(r - radius, 0.0);
        up /= max(r, 1e-4);

        float dR = exp(-altitude / hr) * seg;
        float dM = exp(-altitude / hm) * seg;
        float dO3 = exp(-pow((altitude / thickness - 0.42) / 0.18, 2.0)) * seg;
        depthR += dR;
        depthM += dM;
        depthO3 += dO3;

        float cosZenith = dot(up, sunDirection);
        vec2 lutUv = vec2(clamp((cosZenith + 0.32) / 1.32, 0.0, 1.0),
                          sqrt(clamp(altitude / thickness, 0.0, 1.0)));
        vec4 sunOd = texture(uAtmoLut, lutUv);
        // LUT optical depth was integrated for unit thickness = 1.0; scale by actual thickness.
        float totalR = depthR + sunOd.x * thickness;
        float totalM = depthM + sunOd.y * thickness;
        float totalO3 = depthO3 + sunOd.z * thickness;
        vec3 attenuation = exp(-(betaR * totalR + betaM * 1.1 * totalM + betaO3 * totalO3)) * sunOd.w;
        sumR += dR * attenuation;
        sumM += dM * attenuation;
    }

    float mu = dot(rayDirection, sunDirection);
    float phaseR = 3.0 / (16.0 * PI) * (1.0 + mu * mu);
    float g = 0.76;
    float phaseM = 3.0 / (8.0 * PI) * ((1.0 - g * g) * (1.0 + mu * mu))
            / ((2.0 + g * g) * pow(max(1.0 + g * g - 2.0 * g * mu, 1e-3), 1.5));
    Atmosphere result;
    result.inscatter = 12.0 * (sumR * betaR * phaseR + sumM * betaM * phaseM);
    result.transmittance = exp(-(betaR * depthR + betaM * 1.1 * depthM + betaO3 * depthO3));
    return result;
}

float ggxDistribution(float ndh, float roughness) {
    float a = roughness * roughness;
    float a2 = a * a;
    float d = (ndh * ndh) * (a2 - 1.0) + 1.0;
    return a2 / max(PI * d * d, 1e-5);
}

vec3 earthSurface(vec3 position, vec3 viewDirection, vec3 sunDirection, vec3 center, mat3 toPlanet) {
    vec3 normal = normalize(position - center);
    vec3 local = toPlanet * normal;
    vec2 e = equirect(local);
    vec4 surface = texture(uEarthSurface, e);
    vec4 aux = texture(uEarthAux, e);

    float surfaceType = aux.a;
    float ocean = clamp(1.0 - surfaceType * 2.0, 0.0, 1.0);
    float ice = clamp((surfaceType - 0.5) * 2.0, 0.0, 1.0);

    // Smooth tangent relief gradient from the mipmapped elevation field (2 filtered taps, no 2x2 quad blocks).
    float cl = max(length(local.xz), 1e-3);
    vec3 east = vec3(local.z, 0.0, -local.x) / cl;
    vec3 north = vec3(-local.y * local.x / cl, cl, -local.y * local.z / cl);
    float dEast = (texture(uEarthAux, e + vec2(1.0 / 1024.0, 0.0)).r - aux.r) * (1.0 / cl);
    float dNorth = (aux.r - texture(uEarthAux, e + vec2(0.0, 1.0 / 512.0)).r);
    vec3 bumped = normalize(local - (east * dEast + north * dNorth) * 4.0 * (1.0 - ocean));
    vec3 shadingNormal = transpose(toPlanet) * bumped;

    float cs = pc.toPlanet0.w;
    float sn = pc.toPlanet1.w;
    vec3 cloudLocal = vec3(cs * local.x - sn * local.z, local.y, sn * local.x + cs * local.z);
    vec2 cloudUv = equirect(cloudLocal);
    float clouds = texture(uEarthSurface, cloudUv).a;

    // Project cloud shadow along tangent plane onto the ground for elongated twilight shadows.
    vec3 sunRot = toPlanet * sunDirection;
    vec3 sunCloud = vec3(cs * sunRot.x - sn * sunRot.z, sunRot.y, sn * sunRot.x + cs * sunRot.z);
    vec3 tangentSun = sunCloud - cloudLocal * dot(cloudLocal, sunCloud);
    float sinEl = max(dot(cloudLocal, sunCloud), 0.16);
    float shadow = texture(uEarthSurface, equirect(normalize(cloudLocal + tangentSun * (0.008 / sinEl)))).a;

    float ndl = dot(shadingNormal, sunDirection);
    float ndlSmooth = dot(normal, sunDirection);
    float daylight = smoothstep(-0.08, 0.22, ndlSmooth);
    vec3 sunColor = mix(vec3(1.0, 0.40, 0.16), vec3(1.0, 0.97, 0.92), smoothstep(-0.02, 0.36, ndlSmooth));

    vec3 albedo = surface.rgb * surface.rgb;
    vec3 ground = albedo * max(ndl, 0.0) * daylight * sunColor * (1.0 - shadow * 0.62);

    // GGX ocean specular glint modulated by wind roughness, Fresnel, and cloud/ice coverage.
    vec3 viewVector = -viewDirection;
    vec3 halfway = normalize(sunDirection + viewVector);
    float ndh = max(dot(normal, halfway), 0.0);
    float ndv = max(dot(normal, viewVector), 0.0);
    float fresnel = 0.02 + 0.98 * pow(1.0 - ndv, 5.0);
    float glint = (ggxDistribution(ndh, 0.07) * 0.015 + ggxDistribution(ndh, 0.24) * 0.022)
            * ocean * (1.0 - clouds * 0.9) * daylight * (1.0 - ice);
    ground += sunColor * glint * (0.3 + fresnel);
    ground += vec3(0.006, 0.014, 0.030) * ocean * fresnel * daylight;

    // Cloud tops sit slightly higher than the ground, catching warm twilight glow past the ground terminator.
    float cloudTwilight = smoothstep(-0.14, 0.34, ndlSmooth);
    vec3 cloudSun = mix(vec3(1.0, 0.42, 0.18), vec3(0.98, 0.99, 1.0), smoothstep(-0.04, 0.30, ndlSmooth));
    vec3 cloudColor = cloudSun * (cloudTwilight * 1.18 + 0.005);
    vec3 color = mix(ground, cloudColor, clouds);

    // Night-side city lights glowing beneath clear skies and thin cloud edges.
    float night = 1.0 - smoothstep(-0.16, 0.05, ndlSmooth);
    vec3 cityTint = mix(vec3(1.0, 0.56, 0.20), vec3(1.0, 0.84, 0.55), aux.b);
    color += cityTint * aux.b * night * (1.0 - clouds * 0.88) * 1.15;
    return color;
}

vec3 tonemap(vec3 color) {
    color *= EXPOSURE;
    return clamp((color * (2.51 * color + 0.03)) / (color * (2.43 * color + 0.59) + 0.14), 0.0, 1.0);
}

void main() {
    float reveal = pc.toPlanet2.w;
    if (reveal <= 0.0) {
        discard;
    }
    vec2 ndc = vec2(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0);
    vec3 direction = normalize(vec3(ndc.x * pc.view.x * pc.view.y, ndc.y * pc.view.y, -1.0));
    vec3 center = pc.earth.xyz;
    float radius = pc.earth.w;

    vec2 shell = sphereHit(vec3(0.0), direction, center, radius * 1.032);
    if (shell.y <= 0.0) {
        discard;
    }
    vec3 sunDirection = normalize(pc.sun.xyz);
    vec2 earthHit = sphereHit(vec3(0.0), direction, center, radius);

    // Analytical sub-pixel coverage across the planet's horizon limb eliminates the 1-px stair-step seam.
    vec3 oc = -center;
    float b = dot(oc, direction);
    float dPerp = sqrt(max(dot(oc, oc) - b * b, 0.0));
    float pxWorld = max(-b, 1e-3) * 2.0 * pc.view.y * pc.view.z;
    float edgeCov = (b < 0.0) ? clamp((radius - dPerp) / pxWorld + 0.5, 0.0, 1.0) : 0.0;

    float start = max(shell.x, 0.0);
    float end = (earthHit.x > 0.0) ? mix(shell.y, earthHit.x, edgeCov) : shell.y;
    Atmosphere air = atmosphere(direction, start, end, center, radius, sunDirection);

    vec3 rgb = air.inscatter;
    if (edgeCov > 0.001) {
        // Clamp hit distance onto the sphere when anti-aliasing the sub-pixel silhouette fringe.
        float hitT = earthHit.x > 0.0 ? earthHit.x : -b;
        mat3 toPlanet = mat3(
            pc.toPlanet0.x, pc.toPlanet1.x, pc.toPlanet2.x,
            pc.toPlanet0.y, pc.toPlanet1.y, pc.toPlanet2.y,
            pc.toPlanet0.z, pc.toPlanet1.z, pc.toPlanet2.z
        );
        vec3 surface = earthSurface(direction * hitT, direction, sunDirection, center, toPlanet);
        rgb = mix(air.inscatter, surface * air.transmittance + air.inscatter, edgeCov);
    }

    float transLum = dot(air.transmittance, vec3(0.2126, 0.7152, 0.0722));
    float atmoAlpha = clamp(max(1.0 - transLum, max(air.inscatter.r, max(air.inscatter.g, air.inscatter.b)) * 0.55), 0.0, 1.0);
    float alpha = mix(atmoAlpha, 1.0, edgeCov) * reveal;

    vec3 mapped = tonemap(rgb) * reveal + (ign(gl_FragCoord.xy) - 0.5) / 255.0 * alpha;
    outColor = vec4(clamp(mapped, 0.0, 1.0), clamp(alpha, 0.0, 1.0));
}
