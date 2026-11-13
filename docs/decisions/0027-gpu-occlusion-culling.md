# Architecture decision 0027: Two-phase GPU occlusion culling of terrain sections, off by default

Status: accepted. Implemented 2026-11-06. **Off by default**, opt in with `-Dalkaline.occlusionCulling=true`. It was
checked on this machine's GPU with a synthetic world (below), not in game.

## Context

Decision 0026 named GPU occlusion culling as the one large win left in the world renderer. The flood-fill walk
rejects a section only when no path of open faces leads to it, so one window, door or gap in a wall lets the walk
reach everything behind it. Every section it reaches is drawn.

The user asked for it with one condition: if culling costs more than it saves, leave it off, but do not remove
it. The development machine is a laptop nobody plays on, so its numbers decide nothing about the default for play
hardware (GTX 10 series and older).

## Decision

Two phases per frame, both inside `WorldRenderer`, using indirect draws that already exist:

1. **Before the pass** (`prepare`): a compute dispatch (`occlusion_patch.comp`, mode 0) sets each opaque and cutout
   record's instance count to 1 if its section was seen last frame, otherwise 0. A section always counts as seen
   when the camera is within two blocks of it. The dispatch remembers which sections phase 1 draws, one flag per
   draw slot.
2. **Phase 1:** the opaque and cutout records draw as before; hidden sections cost a zero-instance draw.
3. **Box test:** one cube per visible section (36 vertices, no vertex buffer), grown by a block on every side, is
   depth-tested against phase 1's depth. Depth writes and color are off, faces are not culled, and the fragment
   shader uses `early_fragment_tests`. A fragment that passes writes this frame's stamp into the section's word of
   a per-grid-slot visibility buffer.
4. **Outside the pass** (`VulkanFrame.suspendPass`, then `resumePass` with color and depth loaded): mode 1 sets the
   instance counts of a copy of the solid records (phase 2) to "seen now and not drawn in phase 1". It also sets
   the translucent records to "drawn in either phase".
5. **Phase 2** draws the copy. Translucent terrain draws later, as before.

**Every error is toward drawing.** Phase 1 draws a subset of the frame's terrain, so its depth is never nearer
than the final depth. A box hidden behind it is hidden behind the final frame as well. A section skipped in
phase 2 had no box fragment pass, and its geometry lies inside its box. Nothing pops in: a section that comes into
view is drawn in phase 2 of that same frame. The visibility buffer's first contents are arbitrary. A stale stamp
costs one frame of extra phase-1 draws, never a missing section.

### Vulkan

- `fragmentStoresAndAtomics` (core 1.0 feature, optional) is queried and enabled when present. The box shader
  stores through a buffer reference. Culling also needs multi-draw-indirect. `WorldRenderer.occlusionCullingSupported()`
  reports both, and `setOcclusionCulling(true)` does nothing on a device without them.
- `VulkanComputePipeline` takes its inputs as push constants only. Data is reached through buffer device
  addresses, as the terrain shaders already do, so there are no descriptor sets. Pipelines are created and closed
  outside frames. Closing one waits for the device to go idle.
- `VulkanFrame` gains `suspendPass`/`resumePass`, `bindComputePipeline`, `pushComputeConstants`, `dispatch`,
  `barrier` (a global memory barrier) and `keepAlive` (tracks a buffer reached only by address).
- Barriers:
  - before mode 0, fragment and compute writes → compute; this also orders last frame's stamps;
  - after mode 0, compute → indirect, fragment and compute;
  - before mode 1, fragment → compute;
  - after mode 1, compute → indirect.
- No `drawIndirectCount` is needed: records are patched in place, and a zero-instance draw is close to free.
  That keeps the dependency set to core 1.0 features plus buffer device address, which the renderer already
  requires.

### Not removed, off by default

`GameView` reads `-Dalkaline.occlusionCulling` once. The renderer switch is `WorldRenderer.setOcclusionCulling`,
called outside a frame. A settings entry needs an explicit settings schema change. It should wait for
measurements on target hardware, which decide whether the default changes at all.

## Measurements

`./gradlew :apps:diagnostics:run --args=--occlusion-check`
([OcclusionCheck](../../apps/diagnostics/src/main/java/alkaline/diagnostics/OcclusionCheck.java)). It needs no
Minecraft jar: a synthetic stone world with a noisy texture, radius 8, 900 sections loaded.

- **Setup:** Intel UHD 620 (i3-8145U), Mesa 26.2.6 ANV (Vulkan 1.4.354), Linux 7.3.1 CachyOS, Temurin 25.0.5,
  1280x720 window.
- **Timing:** immediate presentation. Each mode ran 120 warm-up frames and then 600 measured frames. The modes
  alternated off, on, off, on.
- **Frame times** are wall clock and include the CPU; they are not GPU timestamps.

| View | Walk reaches (sections drawn) | off: mean / p50 / p99 (µs) | on: mean / p50 / p99 (µs) |
|---|---|---|---|
| Floor, facing a wall with a window; dense geometry behind it | 69 | 4704 / 4633 / 6328, then 4672 / 4603 / 6132 | 3651 / 3627 / 4994, then 3636 / 3558 / 5122 |
| Above the field, looking across it; almost nothing hidden | 147 | 5603 / 5478 / 7301, then 5622 / 5488 / 7206 | 5974 / 5891 / 7665, then 5944 / 5845 / 7582 |

- **Occluded view:** about 22% less frame time.
- **Open view:** about 6% more, the cost of the boxes, the two dispatches and the pass split.
- **Correctness:** every capture is byte-identical to the reference with culling off. That includes the first
  frame after culling is enabled. At that point the visibility buffer is new, phase 1 draws almost nothing, and
  phase 2 must draw the whole visible set.

Because it loses in the open view, culling stays off by default. On this laptop, a PvP map in open terrain looks
more like the second row than the first. Whether a GTX 10 series card does better is not known: its vertex
throughput is much higher, which shrinks the saving, but so does the box cost. Measure there before changing the
default.

## Not checked

- No in-game run (no 1.8.9 jar on this machine) and no `screen-space-check` against OpenGL.
- No GTX 10 series or older GPU, no AMD, no Windows.
- No GPU timestamps; the frame times above include the CPU, which records a little more work with culling on.
- Entities still use the walk's reach (decision 0026), not the GPU result. Reading the GPU result back would cost
  a frame of latency.
