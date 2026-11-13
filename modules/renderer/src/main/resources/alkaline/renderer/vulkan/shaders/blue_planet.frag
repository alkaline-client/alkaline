// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-10-16.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// "Blue Planet": deep space, a ray-traced Earth, and a satellite in the foreground.
//  - Earth: baked surface/cloud/aux map (blue_planet_bake.frag), relief lighting from the baked elevation,
//    cloud shadows, ocean sun glint, baked city lights on the night side, and an 8-sample single-scattering
//    atmosphere (Rayleigh + Mie) that gives the blue limb and the orange terminator.
//  - Satellite: an analytic model (foil-wrapped bus, two four-panel solar wings, a dish, antennas), lit by the
//    sun and by earthshine, eclipsed by the planet, and supersampled 4x at its edges.
//  - Sky: the Moon at today's real phase (baked craters and maria, earthshine on its dark side) and Venus, Mars,
//    Jupiter and Saturn at today's real elongations from the sun, placed along the ecliptic through the sun.
layout(set = 0, binding = 0) uniform sampler2D planetMap;  // Earth surface, Earth aux, and Moon layers
layout(push_constant) uniform Scene {
    mat4 satellite;  // columns 0-2: local-to-view rotation (w: reveal, moon phase angle, unused); 3: position, scale
    vec4 sun;        // xyz: direction toward the sun (view space); w: time in seconds
    vec4 earth;      // xyz: center (view space); w: radius
    vec4 view;       // x: aspect, y: tan(half vertical fov), z: pixel footprint (1 / height), w: wing angle
    vec4 planets;    // elongations from the sun along the ecliptic (radians): Venus, Mars, Jupiter, Saturn
} pc;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;

const float PI = 3.14159265359;
// The spin axis leans away from the camera, so the visible cap is temperate latitudes rather than the pole.
const vec3 AXIS = normalize(vec3(0.28, 0.70, -0.66));
// Map layout (2048 x 2560): Earth surface in rows 0-1023, Earth aux in 1024-2047, the Moon in 2048-2559 (left half).
const float HALF_TEXEL = 0.5 / 2560.0;
const float LAYER = 1024.0 / 2560.0;
const float SATELLITE_BOUNDS = 3.3;  // farthest model point from the satellite origin, in model units
const float EXPOSURE = 1.1;
const float EARTH_SPIN = 0.010;      // radians per second
const float CLOUD_DRIFT = 0.0035;    // radians per second, on top of the spin
// The Moon is pinned to the empty lower left of the frame: normalized device position and angular radius.
const vec2 MOON_NDC = vec2(-0.64, -0.50);
const float MOON_RADIUS = 0.034;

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

mat3 rotation(vec3 axis, float angle) {
    float c = cos(angle);
    float s = sin(angle);
    vec3 a = axis * (1.0 - c);
    return mat3(
        a.x * axis + vec3(c, axis.z * s, -axis.y * s),
        a.y * axis + vec3(-axis.z * s, c, axis.x * s),
        a.z * axis + vec3(axis.y * s, -axis.x * s, c));
}

/** View direction to planet-fixed coordinates: tilt the axis onto +Y, then undo the spin around it. */
vec3 toPlanet(vec3 v, float spin) {
    vec3 x = normalize(cross(AXIS, vec3(0.0, 0.0, 1.0)));
    vec3 z = cross(x, AXIS);
    vec3 tilted = vec3(dot(v, x), dot(v, AXIS), dot(v, z));
    float c = cos(spin);
    float s = sin(spin);
    return vec3(c * tilted.x - s * tilted.z, tilted.y, s * tilted.x + c * tilted.z);
}

vec3 fromPlanet(vec3 l, float spin) {
    float c = cos(spin);
    float s = sin(spin);
    vec3 tilted = vec3(c * l.x + s * l.z, l.y, -s * l.x + c * l.z);
    vec3 x = normalize(cross(AXIS, vec3(0.0, 0.0, 1.0)));
    vec3 z = cross(x, AXIS);
    return x * tilted.x + AXIS * tilted.y + z * tilted.z;
}

vec2 equirect(vec3 n) {
    return vec2(atan(n.x, n.z) / (2.0 * PI) + 0.5, 0.5 - asin(clamp(n.y, -1.0, 1.0)) / PI);
}

vec4 surfaceLayer(vec2 e) {
    return texture(planetMap, vec2(e.x, clamp(e.y * LAYER, HALF_TEXEL, LAYER - HALF_TEXEL)));
}

vec4 auxLayer(vec2 e) {
    return texture(planetMap, vec2(e.x, LAYER + clamp(e.y * LAYER, HALF_TEXEL, LAYER - HALF_TEXEL)));
}

vec4 moonLayer(vec2 e) {
    // Half-width layer: keep the sample inside it, even where linear filtering reaches across the wrap.
    float u = clamp(e.x, 0.5 / 1024.0, 1.0 - 0.5 / 1024.0) * 0.5;
    return texture(planetMap, vec2(u, 2.0 * LAYER + clamp(e.y * (1.0 - 2.0 * LAYER), HALF_TEXEL,
                                                         1.0 - 2.0 * LAYER - HALF_TEXEL)));
}

// ---- space ------------------------------------------------------------------------------------------------

vec3 starfield(vec3 direction, float time) {
    vec3 color = vec3(0.0);
    for (int layer = 0; layer < 2; layer++) {
        float scale = layer == 0 ? 520.0 : 1200.0;
        vec2 grid = equirect(direction) * vec2(scale * 2.0, scale);
        vec2 cell = floor(grid);
        float present = hash21(cell + float(layer) * 91.7);
        if (present > (layer == 0 ? 0.982 : 0.972)) {
            vec2 center = cell + 0.25 + 0.5 * vec2(hash21(cell + 3.1), hash21(cell + 7.7));
            float distanceToStar = length(grid - center);
            float brightness = pow(hash21(cell + 11.3), 7.0) * (layer == 0 ? 2.2 : 0.5) + 0.025;
            float twinkle = 0.8 + 0.2 * sin(time * (0.7 + 2.0 * hash21(cell)) + hash21(cell + 5.0) * 6.28);
            vec3 tint = mix(vec3(0.68, 0.78, 1.0), vec3(1.0, 0.86, 0.72), hash21(cell + 2.0));
            color += tint * brightness * twinkle * exp(-distanceToStar * distanceToStar * 40.0);
        }
    }
    // A faint band of the galaxy with mottled dust.
    vec3 bandNormal = normalize(vec3(0.35, 0.9, 0.25));
    float band = exp(-pow(dot(direction, bandNormal) * 3.8, 2.0));
    float dust = noise3(direction * 9.0) * 0.6 + noise3(direction * 23.0) * 0.4;
    color += vec3(0.012, 0.013, 0.022) * band * (0.5 + dust);
    return color;
}

// ---- moon and planets -------------------------------------------------------------------------------------

vec3 ndcDirection(vec2 ndc) {
    return normalize(vec3(ndc.x * pc.view.x * pc.view.y, ndc.y * pc.view.y, -1.0));
}

/**
 * The Moon: a sphere with the baked near side facing the camera. Its lighting follows today's phase angle, with
 * the bright limb toward the sun on screen; Lommel-Seeliger shading keeps the full disk bright to its edge, as
 * the regolith does. The dark side carries earthshine, strongest when the Moon is a thin crescent.
 */
vec4 moon(vec3 direction, vec3 sunDirection) {
    vec3 center = ndcDirection(MOON_NDC);
    float along = dot(direction, center);
    vec3 offset = direction - center * along;
    float distanceToCenter = length(offset) / max(along, 1e-4);
    float pixel = 2.0 * pc.view.y * pc.view.z;
    float coverage = clamp((MOON_RADIUS - distanceToCenter) / pixel + 0.5, 0.0, 1.0);
    if (coverage <= 0.0) {
        return vec4(0.0);
    }
    // Sphere normal at this pixel, in a frame where +Z faces the camera.
    vec3 toCamera = -center;
    vec3 up = normalize(vec3(0.0, 1.0, 0.0) - toCamera * toCamera.y);
    vec3 right = cross(up, toCamera);
    vec2 disk = vec2(dot(offset, right), dot(offset, up)) / max(along, 1e-4) / MOON_RADIUS;
    float r2 = min(dot(disk, disk), 1.0);
    vec3 local = vec3(disk, sqrt(1.0 - r2));
    vec2 e = equirect(local);
    vec4 surface = moonLayer(e);
    // Relief from the baked height, in the local east and north tangents.
    float texel = 1.0 / 1024.0;
    float dEast = moonLayer(e + vec2(texel, 0.0)).g - moonLayer(e - vec2(texel, 0.0)).g;
    float dNorth = moonLayer(e - vec2(0.0, texel * 2.0)).g - moonLayer(e + vec2(0.0, texel * 2.0)).g;
    float cl = max(length(local.xz), 1e-3);
    vec3 east = vec3(local.z, 0.0, -local.x) / cl;
    vec3 north = vec3(-local.y * local.x / cl, cl, -local.y * local.z / cl);
    vec3 bumped = normalize(local - (east * dEast + north * dNorth) * 6.0);

    // Light direction in the Moon frame from the phase angle: 0 lights the face we see, PI only its far side.
    vec3 sunLocal = vec3(dot(sunDirection, right), dot(sunDirection, up), 0.0);
    sunLocal = length(sunLocal.xy) > 1e-4 ? normalize(sunLocal) : vec3(1.0, 0.0, 0.0);
    float phase = pc.satellite[1].w;
    vec3 light = normalize(vec3(sunLocal.xy * sin(phase), cos(phase)));
    float incidence = max(dot(bumped, light), 0.0) * smoothstep(-0.02, 0.06, dot(local, light));
    float emission = max(local.z, 0.0);
    float albedo = surface.r;
    vec3 lit = vec3(1.0, 0.98, 0.95) * albedo * 2.0 * incidence / max(incidence + emission, 1e-3);
    float earthshine = 0.5 * (1.0 - cos(phase));
    vec3 ashen = vec3(0.55, 0.65, 0.85) * albedo * 0.09 * earthshine * max(local.z * 0.6 + 0.4, 0.0);
    return vec4(lit + ashen, coverage);
}

/** A planet: a point of light, with its colour and a soft halo so the brightest stand out from the stars. */
vec3 planet(vec3 direction, vec3 position, vec3 tint, float brightness) {
    float pixel = 2.0 * pc.view.y * pc.view.z;
    float angle = length(direction - position) / pixel;
    return tint * brightness * (exp(-angle * angle * 1.3) + 0.05 * exp(-angle * 0.6));
}

/**
 * Venus, Mars, Jupiter and Saturn on the ecliptic: a great circle through the sun (behind the camera) that crosses
 * the visible sky from the upper middle toward the Earth's limb, so planets far from the sun, near opposition,
 * are the ones in view and set behind the Earth, as they would from orbit.
 */
vec3 planets(vec3 direction, vec3 sunDirection) {
    vec3 across = ndcDirection(vec2(0.15, 0.62));
    vec3 tangent = normalize(across - sunDirection * dot(across, sunDirection));
    const vec3 tints[4] = vec3[](vec3(1.0, 0.97, 0.90), vec3(1.0, 0.55, 0.32), vec3(1.0, 0.93, 0.80),
                                 vec3(1.0, 0.88, 0.66));
    const float brightness[4] = float[](5.0, 1.4, 2.6, 1.1);
    vec3 color = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        float elongation = pc.planets[i];
        vec3 position = sunDirection * cos(elongation) + tangent * sin(elongation);
        if (dot(direction, position) > 0.999) {
            color += planet(direction, position, tints[i], brightness[i]);
        }
    }
    return color;
}

// ---- atmosphere -------------------------------------------------------------------------------------------

struct Atmosphere {
    vec3 inscatter;
    vec3 transmittance;
};

Atmosphere atmosphere(vec3 rayDirection, float start, float end, vec3 center, float radius, vec3 sunDirection) {
    float top = radius * 1.028;
    float thickness = top - radius;
    float hr = thickness * 0.22;
    float hm = thickness * 0.08;
    vec3 betaR = vec3(0.030, 0.072, 0.17) / hr;
    float betaM = 0.02 / hm;
    float step = (end - start) / 8.0;
    vec3 sumR = vec3(0.0);
    vec3 sumM = vec3(0.0);
    float depthR = 0.0;
    float depthM = 0.0;
    for (int i = 0; i < 8; i++) {
        vec3 p = rayDirection * (start + step * (float(i) + 0.5));
        vec3 up = p - center;
        float altitude = max(length(up) - radius, 0.0);
        up = normalize(up);
        float dR = exp(-altitude / hr) * step;
        float dM = exp(-altitude / hm) * step;
        depthR += dR;
        depthM += dM;
        float cosZenith = dot(up, sunDirection);
        // Chapman-style air mass toward the sun; the planet's shadow ends the light softly past the terminator.
        float airMass = 1.0 / max(cosZenith + 0.12, 0.035);
        float lit = smoothstep(-0.12, 0.02, cosZenith);
        vec3 attenuation = exp(-(betaR * (depthR + exp(-altitude / hr) * hr * airMass)
                + betaM * 1.1 * (depthM + exp(-altitude / hm) * hm * airMass)));
        sumR += dR * attenuation * lit;
        sumM += dM * attenuation * lit;
    }
    float mu = dot(rayDirection, sunDirection);
    float phaseR = 3.0 / (16.0 * PI) * (1.0 + mu * mu);
    float g = 0.76;
    float phaseM = 3.0 / (8.0 * PI) * ((1.0 - g * g) * (1.0 + mu * mu))
            / ((2.0 + g * g) * pow(1.0 + g * g - 2.0 * g * mu, 1.5));
    Atmosphere result;
    result.inscatter = 11.0 * (sumR * betaR * phaseR + sumM * betaM * phaseM);
    result.transmittance = exp(-(betaR * depthR + betaM * 1.1 * depthM));
    return result;
}

// ---- earth ------------------------------------------------------------------------------------------------

vec3 earthSurface(vec3 position, vec3 viewDirection, vec3 sunDirection, vec3 center, float radius) {
    vec3 normal = normalize(position - center);
    vec3 local = toPlanet(normal, (pc.sun.w * EARTH_SPIN));
    vec2 e = equirect(local);
    vec4 surface = surfaceLayer(e);
    vec4 aux = auxLayer(e);
    float ocean = aux.r;

    // Relief: perturb the normal along the baked elevation gradient (east and north).
    float cl = max(length(local.xz), 1e-3);
    vec3 east = vec3(local.z, 0.0, -local.x) / cl;
    vec3 north = vec3(-local.y * local.x / cl, cl, -local.y * local.z / cl);
    float dEast = auxLayer(e + vec2(1.0 / 2048.0, 0.0)).g - auxLayer(e - vec2(1.0 / 2048.0, 0.0)).g;
    float dNorth = auxLayer(e - vec2(0.0, 1.0 / 1024.0)).g - auxLayer(e + vec2(0.0, 1.0 / 1024.0)).g;
    vec3 bumped = normalize(local - (east * dEast + north * dNorth) * 3.0 * (1.0 - ocean));
    vec3 shadingNormal = fromPlanet(bumped, (pc.sun.w * EARTH_SPIN));

    vec3 cloudLocal = toPlanet(normal, (pc.sun.w * (EARTH_SPIN + CLOUD_DRIFT)));
    vec2 cloudUv = equirect(cloudLocal);
    float clouds = surfaceLayer(cloudUv).a;
    // Shadow of the cloud deck: sample the clouds displaced toward the sun along the surface.
    vec3 sunLocal = toPlanet(sunDirection, (pc.sun.w * (EARTH_SPIN + CLOUD_DRIFT)));
    float shadow = surfaceLayer(equirect(normalize(cloudLocal + sunLocal * 0.012))).a;

    float ndl = dot(shadingNormal, sunDirection);
    float ndlSmooth = dot(normal, sunDirection);
    float daylight = smoothstep(-0.06, 0.22, ndlSmooth);
    vec3 sunColor = mix(vec3(1.0, 0.45, 0.2), vec3(1.0, 0.97, 0.92), smoothstep(0.0, 0.35, ndlSmooth));

    vec3 albedo = surface.rgb;
    vec3 ground = albedo * max(ndl, 0.0) * daylight * sunColor * (1.0 - shadow * 0.55);
    // Ocean glint: a tight sun reflection plus a broad sheen, both with Fresnel and hidden under clouds.
    vec3 viewVector = -viewDirection;
    vec3 halfway = normalize(sunDirection + viewVector);
    float ndh = max(dot(normal, halfway), 0.0);
    float fresnel = 0.02 + 0.98 * pow(1.0 - max(dot(normal, viewVector), 0.0), 5.0);
    float glint = (pow(ndh, 420.0) * 6.0 + pow(ndh, 48.0) * 0.18) * ocean * (1.0 - clouds) * daylight;
    ground += sunColor * glint * (0.25 + fresnel) * (1.0 - aux.a);
    ground += vec3(0.004, 0.010, 0.022) * ocean * fresnel * daylight;

    vec3 cloudColor = vec3(0.95, 0.96, 1.0) * (smoothstep(-0.1, 0.4, ndlSmooth) * 1.15 + 0.004) * sunColor;
    vec3 color = mix(ground, cloudColor, clouds);

    // City lights where the night side is clear.
    float night = 1.0 - smoothstep(-0.18, 0.05, ndlSmooth);
    color += vec3(1.0, 0.58, 0.22) * aux.b * night * (1.0 - clouds * 0.9) * 0.9;
    return color;
}

// ---- satellite --------------------------------------------------------------------------------------------
// Modelled on photographs of a geostationary box-bus communications satellite (SSL 1300 class): a cube wrapped
// in crinkled metallic insulation, an adapter ring and engine on the aft face, two large ribbed reflectors on
// arms at the east and west faces, feeds on the Earth deck, and two long four-panel solar wings on yokes.
// Local axes: X east-west (reflectors), Y north-south (wings), +Z toward Earth, -Z aft.

const int FOIL = 0;
const int BLANKET = 1;
const int METAL = 2;
const int CELLS = 3;
const int REFLECTOR = 4;
const int DARK = 5;

struct Hit {
    float t;
    vec3 normal;   // local space
    int part;
    vec3 local;    // hit point in the part's frame (wing frame for cells)
    vec2 surface;  // 2D surface coordinates for patterns
};

void consider(inout Hit hit, float t, vec3 normal, int part, vec3 local, vec2 surface) {
    if (t > 0.0 && t < hit.t) {
        hit.t = t;
        hit.normal = normal;
        hit.part = part;
        hit.local = local;
        hit.surface = surface;
    }
}

float boxHit(vec3 origin, vec3 inverse, vec3 center, vec3 halfSize, out vec3 normal) {
    vec3 t0 = (center - halfSize - origin) * inverse;
    vec3 t1 = (center + halfSize - origin) * inverse;
    vec3 near = min(t0, t1);
    vec3 far = max(t0, t1);
    float entry = max(max(near.x, near.y), near.z);
    float exit = min(min(far.x, far.y), far.z);
    if (entry > exit || exit < 0.0) {
        return -1.0;
    }
    normal = -sign(inverse) * step(near.yzx, near.xyz) * step(near.zxy, near.xyz);
    return entry;
}

/** Capsule (segment a-b, radius r): struts, arms, yokes, feeds. */
float capsuleHit(vec3 o, vec3 d, vec3 a, vec3 b, float r, out vec3 normal) {
    vec3 ba = b - a;
    vec3 oa = o - a;
    float baba = dot(ba, ba);
    float bard = dot(ba, d);
    float baoa = dot(ba, oa);
    float rdoa = dot(d, oa);
    float oaoa = dot(oa, oa);
    float qa = baba - bard * bard;
    float qb = baba * rdoa - baoa * bard;
    float qc = baba * oaoa - baoa * baoa - r * r * baba;
    float h = qb * qb - qa * qc;
    if (h < 0.0) {
        return -1.0;
    }
    float t = (-qb - sqrt(h)) / qa;
    float y = baoa + t * bard;
    if (y > 0.0 && y < baba) {
        vec3 p = oa + t * d;
        normal = normalize(p - ba * (y / baba));
        return t;
    }
    vec3 oc = y <= 0.0 ? oa : o - b;
    float cb = dot(d, oc);
    float cc = dot(oc, oc) - r * r;
    h = cb * cb - cc;
    if (h < 0.0) {
        return -1.0;
    }
    t = -cb - sqrt(h);
    normal = normalize(oc + t * d);
    return t;
}

/** Open cylinder wall around the Z axis between two depths. */
float tubeZ(vec3 o, vec3 d, float radius, float z0, float z1, out vec3 normal) {
    float a = dot(d.xy, d.xy);
    float b = dot(o.xy, d.xy);
    float c = dot(o.xy, o.xy) - radius * radius;
    float h = b * b - a * c;
    if (a < 1e-8 || h < 0.0) {
        return -1.0;
    }
    h = sqrt(h);
    for (int i = 0; i < 2; i++) {
        float t = (-b + (i == 0 ? -h : h)) / a;
        float z = o.z + d.z * t;
        if (t > 0.0 && z > min(z0, z1) && z < max(z0, z1)) {
            vec2 p = o.xy + d.xy * t;
            normal = vec3(p / radius, 0.0);
            return t;
        }
    }
    return -1.0;
}

/** Flat annulus at depth z, facing -Z (aft). */
float annulusZ(vec3 o, vec3 d, float z, float inner, float outer) {
    if (abs(d.z) < 1e-6) {
        return -1.0;
    }
    float t = (z - o.z) / d.z;
    float r = length(o.xy + d.xy * t);
    return r >= inner && r <= outer ? t : -1.0;
}

void traceBus(vec3 o, vec3 d, vec3 inv, inout Hit hit) {
    vec3 n;
    float t = boxHit(o, inv, vec3(0.0), vec3(0.30, 0.34, 0.30), n);
    if (t > 0.0) {
        vec3 p = o + d * t;
        vec2 surface = abs(n.x) > 0.5 ? p.yz : abs(n.y) > 0.5 ? p.xz : p.xy;
        consider(hit, t, n, FOIL, p, surface);
    }
    // Aft face: launch adapter ring, thermal blanket, engine nozzle, and the ring's cross struts.
    t = tubeZ(o, d, 0.26, -0.30, -0.37, n);
    consider(hit, t, n, METAL, o + d * t, vec2(0.0));
    t = annulusZ(o, d, -0.37, 0.235, 0.26);
    consider(hit, t, vec3(0.0, 0.0, -1.0), METAL, o + d * t, vec2(0.0));
    t = annulusZ(o, d, -0.303, 0.075, 0.24);
    consider(hit, t, vec3(0.0, 0.0, -1.0), BLANKET, o + d * t, (o + d * t).xy);
    t = tubeZ(o, d, 0.075, -0.30, -0.42, n);
    consider(hit, t, n, DARK, o + d * t, vec2(0.0));
    t = annulusZ(o, d, -0.42, 0.0, 0.075);
    consider(hit, t, vec3(0.0, 0.0, -1.0), DARK, o + d * t, vec2(0.0));
    for (int i = 0; i < 4; i++) {
        float angle = float(i) * PI * 0.5 + PI * 0.25;
        vec2 dir = vec2(cos(angle), sin(angle));
        t = capsuleHit(o, d, vec3(dir * 0.085, -0.33), vec3(dir * 0.245, -0.33), 0.008, n);
        consider(hit, t, n, METAL, o + d * t, vec2(0.0));
    }
    // Earth deck: two feed horns aimed at the reflectors and an omni antenna mast.
    for (int s = -1; s <= 1; s += 2) {
        float side = float(s);
        t = capsuleHit(o, d, vec3(side * 0.14, 0.02, 0.30), vec3(side * 0.22, 0.02, 0.42), 0.055, n);
        consider(hit, t, n, BLANKET, o + d * t, vec2(0.0));
    }
    t = capsuleHit(o, d, vec3(0.10, 0.20, 0.30), vec3(0.10, 0.20, 0.66), 0.012, n);
    consider(hit, t, n, METAL, o + d * t, vec2(0.0));
}

void traceReflectors(vec3 o, vec3 d, inout Hit hit) {
    const float SPHERE = 1.1;
    const float RIM = 0.50;
    float depth = sqrt(SPHERE * SPHERE - RIM * RIM);
    for (int s = -1; s <= 1; s += 2) {
        float side = float(s);
        vec3 axis = normalize(vec3(side * 0.45, 0.0, 1.0));
        vec3 rim = vec3(side * 0.90, 0.02, 0.16);
        vec3 center = rim + axis * depth;
        vec2 shell = sphereHit(o, d, center, SPHERE);
        for (int i = 0; i < 2; i++) {
            float t = i == 0 ? shell.x : shell.y;
            vec3 p = o + d * t;
            if (t > 0.0 && t < hit.t && dot(p - center, -axis) > depth) {
                vec3 e1 = normalize(cross(axis, vec3(0.0, 1.0, 0.0)));
                vec3 e2 = cross(axis, e1);
                vec2 surface = vec2(dot(p - rim, e1), dot(p - rim, e2)) / RIM;
                consider(hit, t, normalize(center - p), REFLECTOR, p, surface);
                break;
            }
        }
        // Two arms from the bus edges to the reflector's back.
        vec3 n;
        float t = capsuleHit(o, d, vec3(side * 0.30, 0.26, 0.05), rim + vec3(0.0, 0.22, -0.10), 0.014, n);
        consider(hit, t, n, METAL, o + d * t, vec2(0.0));
        t = capsuleHit(o, d, vec3(side * 0.30, -0.26, 0.05), rim + vec3(0.0, -0.22, -0.10), 0.014, n);
        consider(hit, t, n, METAL, o + d * t, vec2(0.0));
    }
}

void traceWings(vec3 o, vec3 d, float wingAngle, inout Hit hit) {
    // Wing frame: rotated about Y so the cells' +Z faces the sun.
    float c = cos(wingAngle);
    float s = sin(wingAngle);
    vec3 wo = vec3(c * o.x - s * o.z, o.y, s * o.x + c * o.z);
    vec3 wd = vec3(c * d.x - s * d.z, d.y, s * d.x + c * d.z);
    vec3 inv = 1.0 / wd;
    for (int side = -1; side <= 1; side += 2) {
        float y = float(side);
        vec3 n;
        // Yoke: two arms from the drive shaft on the bus face out to the inner panel's corners. The wing turns
        // about the shaft, so the arms meet there and nothing slides across the bus as the wing tracks the sun.
        float t = capsuleHit(wo, wd, vec3(0.0, y * 0.40, 0.0), vec3(0.2, y * 0.64, 0.0), 0.007, n);
        consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), DARK, wo + wd * t, vec2(0.0));
        t = capsuleHit(wo, wd, vec3(0.0, y * 0.40, 0.0), vec3(-0.2, y * 0.64, 0.0), 0.007, n);
        consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), DARK, wo + wd * t, vec2(0.0));
        // The drive shaft itself, round, so it looks the same at every wing angle.
        t = capsuleHit(wo, wd, vec3(0.0, y * 0.33, 0.0), vec3(0.0, y * 0.40, 0.0), 0.03, n);
        consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), DARK, wo + wd * t, vec2(0.0));
        for (int panel = 0; panel < 4; panel++) {
            float centerY = y * (0.64 + 0.31 + float(panel) * 0.645);
            t = boxHit(wo, inv, vec3(0.0, centerY, 0.0), vec3(0.28, 0.31, 0.008), n);
            if (t > 0.0 && t < hit.t) {
                vec3 p = wo + wd * t;
                // Back to the satellite frame for lighting; the pattern stays in wing coordinates.
                consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), CELLS, p,
                         vec2(p.x, p.y - centerY));
            }
        }
    }
}

Hit traceSatellite(vec3 o, vec3 d, float wingAngle) {
    // Start the ray at the model's bounding sphere, not at the camera. From the camera, |o| is about 7 model
    // units against parts 0.007 thick, and the intersection terms cancel badly enough on some GPUs that the thin
    // yoke arms were hit far off their axis: they drew several pixels thick, more so at some wing angles.
    float start = max(sphereHit(o, d, vec3(0.0), SATELLITE_BOUNDS * 1.05).x, 0.0);
    o += d * start;
    Hit hit;
    hit.t = 1e9;
    hit.part = -1;
    vec3 inv = 1.0 / d;
    traceBus(o, d, inv, hit);
    traceReflectors(o, d, hit);
    traceWings(o, d, wingAngle, hit);
    hit.t += start;
    return hit;
}

/**
 * Whether a ray passes within {@code margin} of the satellite: a sphere around the bus and reflectors, or the thin
 * slab the two wings sweep. Most pixels in the satellite's bounding sphere are empty sky and stop here.
 */
bool nearSatellite(vec3 o, vec3 d, float wingAngle, float margin) {
    if (sphereHit(o, d, vec3(0.0), 1.55 + margin).y > 0.0) {
        return true;
    }
    float c = cos(wingAngle);
    float s = sin(wingAngle);
    vec3 wo = vec3(c * o.x - s * o.z, o.y, s * o.x + c * o.z);
    vec3 wd = vec3(c * d.x - s * d.z, d.y, s * d.x + c * d.z);
    vec3 normal;
    return boxHit(wo, 1.0 / wd, vec3(0.0), vec3(0.29, 3.2, 0.02) + margin, normal) > 0.0;
}

/** What a mirror-like surface at worldHit sees along a direction: the planet (lit or night) or black sky. */
vec3 environment(vec3 origin, vec3 direction, vec3 sunDirection, vec3 center, float radius) {
    vec2 earth = sphereHit(origin, direction, center, radius * 1.02);
    if (earth.x > 0.0) {
        vec3 normal = normalize(origin + direction * earth.x - center);
        float lit = smoothstep(-0.1, 0.4, dot(normal, sunDirection));
        return vec3(0.06, 0.12, 0.26) * lit + vec3(0.004, 0.006, 0.012);
    }
    return vec3(0.002, 0.002, 0.004);
}

/**
 * Crumpled multi-layer insulation: the film breaks into flat facets, each tilted its own way, over broad billows.
 * Facet tilts are blended across cell borders so creases stay crisp without one-pixel sparkle, and the facets
 * fade to the billows once a cell is smaller than about two pixels ({@code footprint}: pixel size in cells).
 */
vec2 crinkle(vec2 p, float footprint, out float cellShade) {
    vec2 cell = floor(p);
    vec2 f = fract(p);
    vec2 tilt = vec2(0.0);
    float total = 0.0;
    float nearest = 8.0;
    vec2 nearestCell = cell;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            vec2 c = cell + vec2(x, y);
            vec2 point = vec2(x, y) + vec2(hash21(c), hash21(c + 19.7)) - f;
            float d = dot(point, point);
            float weight = exp(-d * 22.0);
            tilt += (vec2(hash21(c + 3.3), hash21(c + 8.1)) - 0.5) * weight;
            total += weight;
            if (d < nearest) {
                nearest = d;
                nearestCell = c;
            }
        }
    }
    float detail = 1.0 - smoothstep(0.25, 0.6, footprint);
    cellShade = mix(1.0, 0.92 + 0.16 * hash21(nearestCell + 5.5), detail);
    // Billows: the blanket sags and bulges between its tie-downs, a few to each panel.
    vec2 billow = vec2(noise3(vec3(p * 0.11, 1.0)), noise3(vec3(p * 0.11, 9.0))) - 0.5;
    return tilt / max(total, 1e-4) * 0.42 * detail + billow * 0.35;
}

/** Optical solar reflector tiles on the radiator faces: small mirrors in a grid, each set at a hair's tilt. */
vec2 radiatorTiles(vec2 p, float footprint, out float grout) {
    vec2 tile = floor(p);
    vec2 edge = abs(fract(p) - 0.5);
    float detail = 1.0 - smoothstep(0.08, 0.3, footprint);
    grout = (1.0 - smoothstep(0.44, 0.47, max(edge.x, edge.y))) * detail;
    grout = mix(0.15, 1.0 - grout, detail);
    return (vec2(hash21(tile + 2.7), hash21(tile + 6.1)) - 0.5) * 0.05;
}

vec3 shadeSatellite(Hit hit, vec3 rayDirection, mat3 orientation, vec3 sunDirection, vec3 center, float radius,
                    float footprint) {
    vec3 localNormal = hit.normal;
    if (dot(orientation * localNormal, rayDirection) > 0.0) {
        localNormal = -localNormal; // thin, two-sided parts
    }
    vec3 normal = orientation * localNormal;
    vec3 worldHit = rayDirection * hit.t;
    float sunlight = sphereHit(worldHit, sunDirection, center, radius).x > 0.0 ? 0.0 : 1.0;
    // Self-shadowing: one ray toward the sun through the model. Reflectors shade the bus, the bus shades the
    // wing roots; without it every part was lit as if alone, which read as plastic.
    if (sunlight > 0.0) {
        mat3 toLocal = transpose(orientation);
        vec3 shadowOrigin = toLocal * (worldHit - pc.satellite[3].xyz) / pc.satellite[3].w
                + hit.normal * (dot(orientation * hit.normal, rayDirection) > 0.0 ? -0.004 : 0.004);
        if (traceSatellite(shadowOrigin, toLocal * sunDirection, pc.view.w).part >= 0) {
            sunlight = 0.0;
        }
    }
    vec3 base;
    float roughness;
    float metal;
    float transmit = 0.0;
    if (hit.part == FOIL) {
        vec3 tangent = abs(localNormal.y) < 0.9 ? normalize(cross(localNormal, vec3(0.0, 1.0, 0.0))) : vec3(1.0, 0.0, 0.0);
        vec3 bitangent = cross(localNormal, tangent);
        vec2 slope;
        if (abs(localNormal.y) > 0.5) {
            // North and south faces are radiators: mirror tiles that dump heat to space, seen as dark glass.
            float grout;
            slope = radiatorTiles(hit.surface * 26.0, footprint * 26.0, grout);
            base = vec3(0.86, 0.88, 0.92) * grout;
            roughness = 0.03;
        } else {
            // The other faces wear amber Kapton blankets, taped at the seams, with one silvered blanket here and
            // there where a different film was used.
            float shade;
            // Creases run mostly one way, as a blanket folds when it is laced down: stretched facets.
            slope = crinkle(hit.surface * vec2(14.0, 6.0), footprint * 14.0, shade);
            vec2 blanket = floor(hit.surface * vec2(3.2, 2.9));
            float silver = step(0.86, hash21(blanket + 4.0));
            vec2 seam = abs(fract(hit.surface * vec2(3.2, 2.9)) - 0.5);
            float tape = smoothstep(0.47, 0.49, max(seam.x, seam.y)) * (1.0 - smoothstep(0.2, 0.5, footprint * 3.2));
            base = mix(vec3(0.90, 0.55, 0.16), vec3(0.86, 0.86, 0.84), silver) * shade;
            base = mix(base, vec3(0.32), tape);
            // The outer Kapton film scatters a little; a perfect mirror would show only black space.
            roughness = 0.13;
        }
        normal = normalize(orientation * (localNormal + tangent * slope.x + bitangent * slope.y));
        metal = abs(localNormal.y) > 0.5 ? 1.0 : 0.88;
    } else if (hit.part == BLANKET) {
        base = vec3(0.50, 0.49, 0.47);
        roughness = 0.7;
        metal = 0.0;
    } else if (hit.part == METAL) {
        base = vec3(0.62, 0.62, 0.64);
        roughness = 0.35;
        metal = 1.0;
    } else if (hit.part == CELLS) {
        bool front = hit.local.z > 0.0; // wing frame: cells face +Z, toward the sun
        // Fine patterns fade to their average once they shrink below a pixel or two, instead of shimmering.
        // In cell units: the grid lines go before a cell is four pixels wide, where they began to moire.
        float fine = 1.0 - smoothstep(0.12, 0.28, footprint / 0.045);
        vec2 cells = abs(fract(hit.surface / vec2(0.045, 0.06)) - 0.5);
        float gaps = mix(0.18, smoothstep(0.43, 0.48, max(cells.x, cells.y)), fine);
        float busBar = 1.0 - smoothstep(0.004, 0.008, abs(abs(hit.surface.x) - 0.14));
        float frame = smoothstep(0.26, 0.272, abs(hit.surface.x)) + smoothstep(0.29, 0.302, abs(hit.surface.y));
        if (front) {
            // Cells: deep blue under their cover glass, each a shade apart where its coating came out thicker or
            // thinner, with silver interconnect ribbons between them and the bus bars down the panel.
            vec2 cellId = floor(hit.surface / vec2(0.045, 0.06));
            float shadeVariation = mix(0.5, hash21(cellId + 13.0), fine);
            vec3 cell = mix(vec3(0.006, 0.010, 0.045), vec3(0.016, 0.012, 0.062), shadeVariation);
            base = mix(cell, vec3(0.55, 0.56, 0.60), max(gaps * 0.35, busBar * 0.8));
        } else {
            // Back: white-painted face sheet over a honeycomb core, with stiffener ribs across the panel, a
            // harness of cables down its length, and a little tone change from panel to panel.
            float panelTone = 0.92 + 0.08 * hash21(vec2(floor(hit.local.y / 0.645 + 0.5), 7.0));
            vec2 comb = abs(fract(hit.surface / vec2(0.03, 0.026)) - 0.5);
            float core = mix(0.5, smoothstep(0.40, 0.5, max(comb.x, comb.y)), fine);
            float rib = 1.0 - smoothstep(0.006, 0.012, abs(abs(hit.surface.y) - 0.15));
            rib = max(rib, 1.0 - smoothstep(0.006, 0.012, abs(hit.surface.y)));
            float harness = 1.0 - smoothstep(0.008, 0.014, abs(hit.surface.x + 0.05));
            base = vec3(0.70, 0.70, 0.68) * panelTone * (1.0 - core * 0.06);
            base = mix(base, vec3(0.50, 0.50, 0.50), rib * 0.7);
            base = mix(base, vec3(0.16, 0.13, 0.10), harness);
        }
        base = mix(base, vec3(0.45), clamp(frame, 0.0, 1.0));
        // The cover glass is smooth: a broad sun sheen and a mirror image of space and the Earth across it.
        roughness = front ? 0.07 : 0.6;
        metal = front ? 0.5 : 0.0;
    } else if (hit.part == REFLECTOR) {
        // Ribs: a three-by-three grid and the rim, darker against the pale mesh.
        vec2 ribs = abs(hit.surface * 2.0 - round(hit.surface * 2.0));
        float rib = 1.0 - smoothstep(0.012, 0.03, min(ribs.x, ribs.y));
        float rimRing = smoothstep(0.93, 0.97, length(hit.surface));
        base = mix(vec3(0.86, 0.68, 0.36), vec3(0.22, 0.21, 0.20), max(rib, rimRing));
        roughness = 0.55;
        metal = 0.2;
        // Gold-clad wire mesh is partly transparent: lit from behind, the sun glows through it.
        transmit = (1.0 - max(rib, rimRing)) * 0.55;
    } else {
        base = vec3(0.06);
        roughness = 0.5;
        metal = 0.5;
    }
    vec3 viewVector = -rayDirection;
    float ndl = max(dot(normal, sunDirection), 0.0) * sunlight;
    vec3 halfway = normalize(sunDirection + viewVector);
    float shininess = 2.0 / max(roughness * roughness, 0.002);
    vec3 f0 = mix(vec3(0.04), base, metal);
    float fresnel = pow(1.0 - max(dot(halfway, viewVector), 0.0), 5.0);
    vec3 fresnelColor = f0 + (1.0 - f0) * fresnel;
    vec3 specular = fresnelColor * min(pow(max(dot(normal, halfway), 0.0), shininess) * (shininess + 2.0) / 8.0, 60.0) * ndl;
    vec3 diffuse = base * (1.0 - metal) * ndl;
    // Mirror-like parts reflect what is around them: mostly black sky, the planet's blue, sometimes the sun.
    vec3 reflected = environment(worldHit, reflect(rayDirection, normal), sunDirection, center, radius) * fresnelColor * metal;
    vec3 toEarth = normalize(center - worldHit);
    float earthLit = 0.25 + 0.5 * max(dot(-toEarth, sunDirection), 0.0);
    vec3 earthshine = vec3(0.07, 0.12, 0.24) * max(dot(normal, toEarth), 0.0) * earthLit;
    // Backlit edges: surfaces seen at a grazing angle pick up a thin rim of light, but only where they face the
    // sun. Without that check every round strut and shaft (all grazing) glowed white, and the glow grew and
    // shrank as the satellite swayed.
    float grazing = pow(1.0 - abs(dot(normal, viewVector)), 4.0);
    float behind = max(dot(rayDirection, sunDirection), 0.0);
    float facing = smoothstep(0.0, 0.35, dot(normal, sunDirection));
    vec3 rim = vec3(1.0, 0.9, 0.75) * grazing * behind * facing * sunlight * 0.8;
    vec3 transmitted = base * transmit * max(dot(-normal, sunDirection), 0.0) * sunlight * 2.2;
    return diffuse * 2.8 + specular * 2.4 + reflected * 3.0 + earthshine * base * (1.0 - metal * 0.6) * 1.2
            + rim * mix(vec3(1.0), base, 0.5) + transmitted + base * 0.01;
}

// ---- composition ------------------------------------------------------------------------------------------

vec3 tonemap(vec3 color) {
    color *= EXPOSURE;
    return clamp((color * (2.51 * color + 0.03)) / (color * (2.43 * color + 0.59) + 0.14), 0.0, 1.0);
}

vec3 rayAt(vec2 screenUv) {
    vec2 ndc = vec2(screenUv.x * 2.0 - 1.0, 1.0 - screenUv.y * 2.0);
    return normalize(vec3(ndc.x * pc.view.x * pc.view.y, ndc.y * pc.view.y, -1.0));
}

/** The sun: a white-hot disk, a warm glow, and faint six-point diffraction spikes; hidden behind the planet. */
vec3 sunGlare(vec3 direction, vec3 sunDirection, vec2 screenUv, vec3 center, float radius) {
    float cosAngle = dot(direction, sunDirection);
    float angle = acos(clamp(cosAngle, -1.0, 1.0));
    float hidden = sphereHit(vec3(0.0), sunDirection, center, radius).x > 0.0 ? 1.0 : 0.0;
    // Near the limb the sun's light still blooms through the atmosphere, so only the disk and spikes vanish.
    float disk = (1.0 - smoothstep(0.0095, 0.0115, angle)) * 70.0;
    vec3 glow = vec3(1.0, 0.86, 0.66) * (exp(-angle * 80.0) * 2.0 + exp(-angle * 16.0) * 0.16 + exp(-angle * 4.0) * 0.018);
    vec3 spikes = vec3(0.0);
    if (sunDirection.z < 0.0) {
        vec2 sunNdc = vec2(sunDirection.x / (-sunDirection.z) / (pc.view.x * pc.view.y),
                           sunDirection.y / (-sunDirection.z) / pc.view.y);
        vec2 ndc = vec2(screenUv.x * 2.0 - 1.0, 1.0 - screenUv.y * 2.0);
        vec2 offset = (ndc - sunNdc) * vec2(pc.view.x, 1.0);
        float r = length(offset);
        float phi = atan(offset.y, offset.x) + 0.3;
        float rays = pow(abs(cos(phi * 3.0)), 1400.0);
        spikes = vec3(1.0, 0.92, 0.8) * rays * exp(-r * 16.0) * 0.35;
    }
    return (vec3(disk) + spikes) * (1.0 - hidden) + glow * (1.0 - hidden * 0.85);
}

vec3 background(vec3 direction, vec3 sunDirection, float time, vec3 center, float radius) {
    vec3 color = starfield(direction, time) + planets(direction, sunDirection);
    float reveal = pc.satellite[0].w;
    // The Moon hides the stars behind it, its dark side included.
    vec4 moonColor = moon(direction, sunDirection);
    color = mix(color, moonColor.rgb, moonColor.a * reveal);
    vec2 earthHit = sphereHit(vec3(0.0), direction, center, radius);
    vec2 shell = sphereHit(vec3(0.0), direction, center, radius * 1.028);
    if (shell.y > 0.0) {
        float start = max(shell.x, 0.0);
        float end = earthHit.x > 0.0 ? earthHit.x : shell.y;
        Atmosphere air = atmosphere(direction, start, end, center, radius, sunDirection);
        // Until the planet map is baked (reveal 0), the Earth fades in over empty space.
        vec3 composite;
        if (earthHit.x > 0.0) {
            vec3 surface = earthSurface(direction * earthHit.x, direction, sunDirection, center, radius);
            composite = surface * air.transmittance + air.inscatter;
        } else {
            composite = color * air.transmittance + air.inscatter;
        }
        color = mix(color, composite, reveal);
    }
    return color;
}

void main() {
    vec3 sunDirection = normalize(pc.sun.xyz);
    float time = pc.sun.w;
    vec3 center = pc.earth.xyz;
    float radius = pc.earth.w;
    vec3 direction = rayAt(uv);
    vec3 color = background(direction, sunDirection, time, center, radius);
    if (sphereHit(vec3(0.0), direction, center, radius).x < 0.0) {
        color += sunGlare(direction, sunDirection, uv, center, radius);
    }

    mat3 orientation = mat3(pc.satellite);
    vec3 position = pc.satellite[3].xyz;
    float scale = pc.satellite[3].w;
    mat3 toLocal = transpose(orientation);
    vec3 localOrigin = toLocal * (-position) / scale;
    float distanceToSatellite = length(position);
    // Size of one pixel at the satellite, in model units: the reject margin and the texture filter width.
    float pixelLocal = distanceToSatellite * 2.0 * pc.view.y * pc.view.z / scale;
    if (sphereHit(vec3(0.0), direction, position, SATELLITE_BOUNDS * scale * 1.05).y > 0.0
            && nearSatellite(localOrigin, toLocal * direction, pc.view.w, pixelLocal * 2.0)) {
        vec2 offsets[4] = vec2[](vec2(-0.125, -0.375), vec2(0.375, -0.125), vec2(0.125, 0.375), vec2(-0.375, 0.125));
        float earthT = sphereHit(vec3(0.0), direction, center, radius).x;
        // One loop the compiler cannot unroll (its bound is not a constant), so tracing and shading are inlined
        // once each: unrolled, this shader spilled heavily and ran at the narrowest SIMD width on Intel GPUs.
        int samples = 4 + int(min(pc.view.z, 0.0));
        Hit first;
        vec3 firstRay = direction;
        int firstCount = 0;
        int covered = 0;
        vec3 accumulated = vec3(0.0);
        for (int s = 0; s < samples; s++) {
            vec3 ray = rayAt(uv + offsets[s] * pc.view.z * vec2(1.0 / pc.view.x, 1.0));
            Hit hit = traceSatellite(localOrigin, toLocal * ray, pc.view.w);
            hit.t *= scale;
            if (hit.part < 0 || (earthT > 0.0 && hit.t > earthT)) {
                continue;
            }
            covered++;
            if (firstCount == 0) {
                first = hit;
                firstRay = ray;
                firstCount = 1;
            } else if (hit.part == first.part && dot(hit.normal, first.normal) > 0.98) {
                // Same surface as the first sample: its textures filter themselves, so the first shading stands
                // in for this sample too.
                firstCount++;
            } else {
                accumulated += shadeSatellite(hit, ray, orientation, sunDirection, center, radius, pixelLocal);
            }
        }
        if (covered > 0) {
            accumulated += shadeSatellite(first, firstRay, orientation, sunDirection, center, radius, pixelLocal)
                    * float(firstCount);
            color = mix(color, accumulated / float(covered), float(covered) * 0.25);
        }
    }
    outColor = vec4(tonemap(color), 1.0);
}
