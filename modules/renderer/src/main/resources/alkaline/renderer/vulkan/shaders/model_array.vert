// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-12-15.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
#extension GL_EXT_buffer_reference : require
// Instanced models sampling from a shared 2D texture array (header.w holds texture array layer index).
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Instances { uvec4 records[]; };
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Matrices { vec4 rows[]; };
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Fog { vec4 color; vec4 params; };
layout(push_constant) uniform Scene {
    mat4 viewProjection;
    Instances instances;
    Matrices matrices;
    vec4 light0;
    vec4 light1;
    Fog fog;
} scene;
layout(location = 0) in vec3 inPosition;
layout(location = 1) in vec2 inUv;
layout(location = 2) in vec4 inNormal;
layout(location = 3) in uint inPart;
layout(location = 0) out vec2 uv;
layout(location = 1) out vec4 tint;
layout(location = 2) out vec4 overlay;
layout(location = 3) out vec3 shade;
layout(location = 4) out float fog;
layout(location = 5) flat out float texLayer;

void main() {
    uvec4 record = scene.instances.records[gl_InstanceIndex];
    uvec4 header = floatBitsToUint(scene.matrices.rows[record.x]);
    if (((inPart < 32u ? header.x >> inPart : header.y >> (inPart - 32u)) & 1u) == 0u) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        uv = inUv;
        tint = vec4(0.0);
        overlay = vec4(0.0);
        shade = vec3(0.0);
        fog = 0.0;
        texLayer = 0.0;
        return;
    }
    uint base = header.z + inPart * 3u;
    vec4 r0 = scene.matrices.rows[base];
    vec4 r1 = scene.matrices.rows[base + 1u];
    vec4 r2 = scene.matrices.rows[base + 2u];
    vec4 local = vec4(inPosition, 1.0);
    vec3 world = vec3(dot(r0, local), dot(r1, local), dot(r2, local));
    gl_Position = scene.viewProjection * vec4(world, 1.0);
    vec4 fogParams = scene.fog.params;
    if (fogParams.y < 0.5) {
        fog = 0.0;
    } else {
        float distance = length(world);
        if (fogParams.z > 0.0) {
            fog = 1.0 - exp(-fogParams.z * distance);
        } else {
            fog = clamp((distance - scene.fog.color.w) / max(fogParams.x - scene.fog.color.w, 1.0), 0.0, 1.0);
        }
    }

    vec3 normal = vec3(dot(r0.xyz, inNormal.xyz), dot(r1.xyz, inNormal.xyz), dot(r2.xyz, inNormal.xyz));
    float length2 = dot(normal, normal);
    normal = length2 > 0.0 ? normal * inversesqrt(length2) : vec3(0.0);
    float diffuse = scene.light1.w
            + 0.6 * (max(dot(normal, scene.light0.xyz), 0.0) + max(dot(normal, scene.light1.xyz), 0.0));
    vec4 light = unpackUnorm4x8(record.w);
    shade = (light.a < 0.5 ? vec3(1.0) : min(vec3(diffuse), vec3(1.0))) * light.rgb;
    uv = inUv;
    tint = unpackUnorm4x8(record.y);
    overlay = unpackUnorm4x8(record.z);
    texLayer = float(header.w);
}
