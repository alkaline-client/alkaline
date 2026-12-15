// SPDX-License-Identifier: CC0-1.0
// Original Alkaline shader; authored for this renderer on 2026-11-06.
// Dedicated to the public domain under CC0 1.0: https://creativecommons.org/publicdomain/zero/1.0/
// Shared by the section occlusion stages (WorldRenderer, decision 0027). Origins are the terrain's per-draw origins;
// their w word carries the section's grid slot (low 31 bits) and, in bit 31, that the camera is so close the
// section is always drawn. Visibility holds, per grid slot, the last frame stamp at which a box fragment of that
// section passed the depth test.
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Origins { vec4 values[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) buffer Words { uint values[]; };
