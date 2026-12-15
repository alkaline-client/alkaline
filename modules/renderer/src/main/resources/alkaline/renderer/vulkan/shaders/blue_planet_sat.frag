// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-12-11.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// Foreground geostationary satellite pass for Blue Planet (scissored to its tight screen bounding box).
// Samples Earth's surface map for realistic reflection instead of flat blue, applies reveal fade cleanly,
// and refines silhouette edges with 4x rotated-grid supersampling while interior pixels shade once.
layout(set = 0, binding = 0) uniform sampler2D earthSurface;
layout(push_constant) uniform SatPush {
    mat4 satellite; // col 0..2: orientation (w: reveal, cosWing, sinWing); col 3: position, scale
    vec4 sun;       // xyz: unit sun direction, w: time
    vec4 earth;     // xyz: center, w: radius
    vec4 view;      // x: aspect, y: tan(half vertical fov), z: 1 / height, w: unused
} pc;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 outColor;

const float PI = 3.14159265359;
const float SATELLITE_BOUNDS = 3.3;
const float EXPOSURE = 1.15;

const int FOIL = 0;
const int BLANKET = 1;
const int METAL = 2;
const int CELLS = 3;
const int REFLECTOR = 4;
const int DARK = 5;

struct Hit {
    float t;
    vec3 normal;
    int part;
    vec3 local;
    vec2 surface;
};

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
        vec3 n;
        float t = capsuleHit(o, d, vec3(side * 0.30, 0.26, 0.05), rim + vec3(0.0, 0.22, -0.10), 0.014, n);
        consider(hit, t, n, METAL, o + d * t, vec2(0.0));
        t = capsuleHit(o, d, vec3(side * 0.30, -0.26, 0.05), rim + vec3(0.0, -0.22, -0.10), 0.014, n);
        consider(hit, t, n, METAL, o + d * t, vec2(0.0));
    }
}

void traceWings(vec3 o, vec3 d, float c, float s, inout Hit hit) {
    vec3 wo = vec3(c * o.x - s * o.z, o.y, s * o.x + c * o.z);
    vec3 wd = vec3(c * d.x - s * d.z, d.y, s * d.x + c * d.z);
    vec3 inv = 1.0 / wd;
    for (int side = -1; side <= 1; side += 2) {
        float y = float(side);
        vec3 n;
        float t = capsuleHit(wo, wd, vec3(0.0, y * 0.40, 0.0), vec3(0.2, y * 0.64, 0.0), 0.007, n);
        consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), DARK, wo + wd * t, vec2(0.0));
        t = capsuleHit(wo, wd, vec3(0.0, y * 0.40, 0.0), vec3(-0.2, y * 0.64, 0.0), 0.007, n);
        consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), DARK, wo + wd * t, vec2(0.0));
        t = capsuleHit(wo, wd, vec3(0.0, y * 0.33, 0.0), vec3(0.0, y * 0.40, 0.0), 0.03, n);
        consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), DARK, wo + wd * t, vec2(0.0));
        for (int panel = 0; panel < 4; panel++) {
            float centerY = y * (0.64 + 0.31 + float(panel) * 0.645);
            t = boxHit(wo, inv, vec3(0.0, centerY, 0.0), vec3(0.28, 0.31, 0.008), n);
            if (t > 0.0 && t < hit.t) {
                vec3 p = wo + wd * t;
                consider(hit, t, vec3(c * n.x + s * n.z, n.y, -s * n.x + c * n.z), CELLS, p,
                         vec2(p.x, p.y - centerY));
            }
        }
    }
}

Hit traceSatellite(vec3 o, vec3 d, float c, float s) {
    float start = max(sphereHit(o, d, vec3(0.0), SATELLITE_BOUNDS * 1.05).x, 0.0);
    o += d * start;
    Hit hit;
    hit.t = 1e9;
    hit.part = -1;
    vec3 inv = 1.0 / d;
    traceBus(o, d, inv, hit);
    traceReflectors(o, d, hit);
    traceWings(o, d, c, s, hit);
    hit.t += start;
    return hit;
}

bool nearSatellite(vec3 o, vec3 d, float c, float s, float margin) {
    if (sphereHit(o, d, vec3(0.0), 1.55 + margin).y > 0.0) {
        return true;
    }
    vec3 wo = vec3(c * o.x - s * o.z, o.y, s * o.x + c * o.z);
    vec3 wd = vec3(c * d.x - s * d.z, d.y, s * d.x + c * d.z);
    vec3 normal;
    return boxHit(wo, 1.0 / wd, vec3(0.0), vec3(0.29, 3.2, 0.02) + margin, normal) > 0.0;
}

vec3 environment(vec3 origin, vec3 direction, vec3 sunDirection, vec3 center, float radius) {
    vec2 earth = sphereHit(origin, direction, center, radius * 1.02);
    if (earth.x > 0.0) {
        vec3 n = normalize(origin + direction * earth.x - center);
        float lit = smoothstep(-0.1, 0.4, dot(n, sunDirection));
        vec2 eq = vec2(atan(n.x, n.z) / (2.0 * PI) + 0.5, 0.5 - asin(clamp(n.y, -1.0, 1.0)) / PI);
        vec4 s = textureLod(earthSurface, eq, 4.0);
        vec3 earthCol = mix(s.rgb * s.rgb, vec3(0.85, 0.90, 0.96), s.a);
        return (earthCol * 0.35 + vec3(0.04, 0.09, 0.22)) * lit + vec3(0.004, 0.006, 0.012);
    }
    return vec3(0.002, 0.002, 0.004);
}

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
    vec2 billow = vec2(noise3(vec3(p * 0.11, 1.0)), noise3(vec3(p * 0.11, 9.0))) - 0.5;
    return tilt / max(total, 1e-4) * 0.42 * detail + billow * 0.35;
}

vec2 radiatorTiles(vec2 p, float footprint, out float grout) {
    vec2 tile = floor(p);
    vec2 edge = abs(fract(p) - 0.5);
    float detail = 1.0 - smoothstep(0.08, 0.3, footprint);
    grout = (1.0 - smoothstep(0.44, 0.47, max(edge.x, edge.y))) * detail;
    grout = mix(0.15, 1.0 - grout, detail);
    return (vec2(hash21(tile + 2.7), hash21(tile + 6.1)) - 0.5) * 0.05;
}

vec3 shadeSatellite(Hit hit, vec3 rayDirection, mat3 orientation, vec3 sunDirection, vec3 center, float radius,
                    float footprint, float cosW, float sinW) {
    vec3 localNormal = hit.normal;
    if (dot(orientation * localNormal, rayDirection) > 0.0) {
        localNormal = -localNormal;
    }
    vec3 normal = orientation * localNormal;
    vec3 worldHit = rayDirection * hit.t;
    float sunlight = sphereHit(worldHit, sunDirection, center, radius).x > 0.0 ? 0.0 : 1.0;
    if (sunlight > 0.0) {
        mat3 toLocal = transpose(orientation);
        vec3 shadowOrigin = toLocal * (worldHit - pc.satellite[3].xyz) / pc.satellite[3].w
                + hit.normal * (dot(orientation * hit.normal, rayDirection) > 0.0 ? -0.004 : 0.004);
        if (traceSatellite(shadowOrigin, toLocal * sunDirection, cosW, sinW).part >= 0) {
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
            float grout;
            slope = radiatorTiles(hit.surface * 26.0, footprint * 26.0, grout);
            base = vec3(0.86, 0.88, 0.92) * grout;
            roughness = 0.03;
        } else {
            float shade;
            slope = crinkle(hit.surface * vec2(14.0, 6.0), footprint * 14.0, shade);
            vec2 blanket = floor(hit.surface * vec2(3.2, 2.9));
            float silver = step(0.86, hash21(blanket + 4.0));
            vec2 seam = abs(fract(hit.surface * vec2(3.2, 2.9)) - 0.5);
            float tape = smoothstep(0.47, 0.49, max(seam.x, seam.y)) * (1.0 - smoothstep(0.2, 0.5, footprint * 3.2));
            base = mix(vec3(0.90, 0.55, 0.16), vec3(0.86, 0.86, 0.84), silver) * shade;
            base = mix(base, vec3(0.32), tape);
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
        bool front = hit.local.z > 0.0;
        float fine = 1.0 - smoothstep(0.12, 0.28, footprint / 0.045);
        vec2 cells = abs(fract(hit.surface / vec2(0.045, 0.06)) - 0.5);
        float gaps = mix(0.18, smoothstep(0.43, 0.48, max(cells.x, cells.y)), fine);
        float busBar = 1.0 - smoothstep(0.004, 0.008, abs(abs(hit.surface.x) - 0.14));
        float frame = smoothstep(0.26, 0.272, abs(hit.surface.x)) + smoothstep(0.29, 0.302, abs(hit.surface.y));
        if (front) {
            vec2 cellId = floor(hit.surface / vec2(0.045, 0.06));
            float shadeVariation = mix(0.5, hash21(cellId + 13.0), fine);
            vec3 cell = mix(vec3(0.006, 0.010, 0.045), vec3(0.016, 0.012, 0.062), shadeVariation);
            base = mix(cell, vec3(0.55, 0.56, 0.60), max(gaps * 0.35, busBar * 0.8));
        } else {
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
        roughness = front ? 0.08 : 0.6;
        metal = front ? 0.45 : 0.0;
    } else if (hit.part == REFLECTOR) {
        vec2 ribs = abs(hit.surface * 2.0 - round(hit.surface * 2.0));
        float rib = 1.0 - smoothstep(0.012, 0.03, min(ribs.x, ribs.y));
        float rimRing = smoothstep(0.93, 0.97, length(hit.surface));
        base = mix(vec3(0.86, 0.68, 0.36), vec3(0.22, 0.21, 0.20), max(rib, rimRing));
        roughness = 0.55;
        metal = 0.2;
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
    vec3 specular = fresnelColor * min(pow(max(dot(normal, halfway), 0.0), shininess) * (shininess + 2.0) / 8.0, 50.0) * ndl;
    vec3 diffuse = base * (1.0 - metal) * ndl;
    vec3 reflected = environment(worldHit, reflect(rayDirection, normal), sunDirection, center, radius) * fresnelColor * metal;
    vec3 toEarth = normalize(center - worldHit);
    float earthLit = 0.25 + 0.5 * max(dot(-toEarth, sunDirection), 0.0);
    vec3 earthshine = vec3(0.08, 0.14, 0.28) * max(dot(normal, toEarth), 0.0) * earthLit;
    float grazing = pow(1.0 - abs(dot(normal, viewVector)), 4.0);
    float behind = max(dot(rayDirection, sunDirection), 0.0);
    float facing = smoothstep(0.0, 0.35, dot(normal, sunDirection));
    vec3 rim = vec3(1.0, 0.9, 0.75) * grazing * behind * facing * sunlight * 0.85;
    vec3 transmitted = base * transmit * max(dot(-normal, sunDirection), 0.0) * sunlight * 2.2;
    return diffuse * 2.4 + specular * 2.0 + reflected * 2.8 + earthshine * base * (1.0 - metal * 0.6) * 1.4
            + rim * mix(vec3(1.0), base, 0.5) + transmitted + base * 0.012;
}

vec3 rayAt(vec2 screenUv) {
    vec2 ndc = vec2(screenUv.x * 2.0 - 1.0, 1.0 - screenUv.y * 2.0);
    return normalize(vec3(ndc.x * pc.view.x * pc.view.y, ndc.y * pc.view.y, -1.0));
}

vec3 tonemap(vec3 color) {
    color *= EXPOSURE;
    return clamp((color * (2.51 * color + 0.03)) / (color * (2.43 * color + 0.59) + 0.14), 0.0, 1.0);
}

void main() {
    float reveal = pc.satellite[0].w;
    if (reveal <= 0.0) {
        discard;
    }
    vec3 direction = rayAt(uv);
    mat3 orientation = mat3(pc.satellite);
    vec3 position = pc.satellite[3].xyz;
    float scale = pc.satellite[3].w;
    float cosW = pc.satellite[1].w;
    float sinW = pc.satellite[2].w;
    mat3 toLocal = transpose(orientation);
    vec3 localOrigin = toLocal * (-position) / scale;
    float distanceToSatellite = length(position);
    float pixelLocal = distanceToSatellite * 2.0 * pc.view.y * pc.view.z / scale;
    if (sphereHit(vec3(0.0), direction, position, SATELLITE_BOUNDS * scale * 1.05).y <= 0.0
            || !nearSatellite(localOrigin, toLocal * direction, cosW, sinW, pixelLocal * 2.0)) {
        discard;
    }
    vec3 sunDirection = normalize(pc.sun.xyz);
    vec3 center = pc.earth.xyz;
    float radius = pc.earth.w;
    float earthT = sphereHit(vec3(0.0), direction, center, radius).x;

    vec2 offsets[4] = vec2[](vec2(-0.125, -0.375), vec2(0.375, -0.125), vec2(0.125, 0.375), vec2(-0.375, 0.125));
    int samples = 4 + int(min(pc.view.z, 0.0));
    Hit first;
    vec3 firstRay = direction;
    int firstCount = 0;
    int covered = 0;
    vec3 accumulated = vec3(0.0);
    for (int s = 0; s < samples; s++) {
        vec3 ray = rayAt(uv + offsets[s] * pc.view.z * vec2(1.0 / pc.view.x, 1.0));
        Hit hit = traceSatellite(localOrigin, toLocal * ray, cosW, sinW);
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
            firstCount++;
        } else {
            accumulated += shadeSatellite(hit, ray, orientation, sunDirection, center, radius, pixelLocal, cosW, sinW);
        }
    }
    if (covered == 0) {
        discard;
    }
    accumulated += shadeSatellite(first, firstRay, orientation, sunDirection, center, radius, pixelLocal, cosW, sinW)
            * float(firstCount);
    float cov = float(covered) * 0.25;
    vec3 mapped = tonemap(accumulated / float(covered));
    float alpha = cov * reveal;
    outColor = vec4(mapped * alpha, alpha);
}
