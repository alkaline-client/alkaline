// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-10-16, revised 2026-11-06.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
#version 450
// One instanced rounded rectangle per glass region, positioned in pixels.
layout(push_constant) uniform Glass {
    vec2 screenSize;
    vec2 regionScale;  // UI pixels to framebuffer pixels
    float margin;      // framebuffer pixels drawn around each region: the antialiased edge, and Liquid's shadow
} pc;
layout(location = 0) in vec4 inRect;     // left, top, right, bottom (UI pixels)
layout(location = 1) in float inRadius;  // UI pixels
layout(location = 2) in vec4 inTint;     // straight alpha
layout(location = 3) in float inOpacity;
layout(location = 4) in vec2 inFlow;     // where the pointer is over a flowing control, -1..1 from its center
layout(location = 5) in vec2 inPress;    // how pressed it is, and how hovered, 0..1 (all spring-animated by the UI)
layout(location = 0) out vec2 pixel;
layout(location = 1) flat out vec4 rect;
layout(location = 2) flat out float radius;
layout(location = 3) flat out vec4 tint;
layout(location = 4) flat out float opacity;
layout(location = 5) flat out vec2 flow;
layout(location = 6) flat out vec2 press;

void main() {
    vec4 scaled = inRect * pc.regionScale.xyxy;
    vec2 corner = vec2((gl_VertexIndex & 2) != 0 ? 1.0 : 0.0, (gl_VertexIndex & 1) != 0 ? 1.0 : 0.0);
    // Pad so the antialiased edge (and a shadow, when the material casts one) is not clipped, nor a flowing
    // control's lean and swell (see glass_liquid.frag).
    float scale = min(pc.regionScale.x, pc.regionScale.y);
    float flowRoom = inFlow != vec2(0.0) || inPress != vec2(0.0)
            ? 6.0 * scale + 0.06 * max(scaled.z - scaled.x, scaled.w - scaled.y) : 0.0;
    vec2 position = mix(scaled.xy - pc.margin - flowRoom, scaled.zw + pc.margin + flowRoom, corner);
    pixel = position;
    rect = scaled;
    radius = inRadius * min(pc.regionScale.x, pc.regionScale.y);
    tint = inTint;
    opacity = inOpacity;
    flow = inFlow;
    press = inPress;
    gl_Position = vec4(position / pc.screenSize * 2.0 - 1.0, 0.0, 1.0);
}
