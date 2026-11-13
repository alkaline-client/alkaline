# Architecture decision 0026: Entity culling, particle records, Java hot paths and the replay foundation

Status: accepted. Implemented 2026-11-06. Rendering changes compile and pass their unit tests; none was run in game
(see Not checked).

## Context

The user asked for four things: Alkaline Replay (record and play back, smoother than Lunar Client's Rewind; data
screenshots whose camera can move later; a video editing kit in Rust), renderer work on entities and models (with
the Accelerated Rendering mod as a reference), particles, the world renderer (only large wins) and text (micro
optimizations are enough), and closer attention to the Java and Kotlin code.

The machine used had no Minecraft 1.8.9 jar, so no world could be drawn. Everything below was measured with JMH
or checked by unit tests. Nothing was checked on screen.

## Entities: Accelerated Rendering is already the baseline

Accelerated Rendering caches entity meshes and transforms their vertices on the GPU with compute shaders, then
draws them with the ordinary shader ([Modrinth](https://modrinth.com/mod/hKeZP11p),
[CurseForge port](https://www.curseforge.com/minecraft/mc-mods/acceleratedrendering-ported)). `ModelRenderer` already
goes further: geometry is uploaded once, the vertex shader applies each part's matrix, and every instance of a
model and texture pair is one instanced draw, with no compute pass and no transformed copy. Copying the mod's
approach would add a pass.

What was missing was **culling**. `EntityView` posed, wrote and drew every entity within 128 blocks, behind the
camera and behind walls included. Vanilla draws only the entities of the render chunks its visibility walk reached,
and only when their box touches the frustum (`RenderGlobal.renderEntities`, `Render.shouldRender`).

- `WorldRenderer.sectionReached(x, y, z)` asks whether the last visibility walk reached a section. The walk's marks
  are already kept per slot, so this costs nothing extra. Sections outside the grid, and every section when the
  walk fell back to the frustum, count as reached.
- `WorldRenderer.boxInFrustum` tests a camera-relative box against the frustum planes of the last `prepare`, eye
  transform included.
- `EntityView.culled` applies both to models, shadows and name tags, before an entity is animated. The box is
  the entity's width and height widened by a block on every side. Paintings and item frames get 2.5 blocks, the
  largest painting being 4x4. Exempt, as in vanilla: the viewer, the viewer's mount, fishing hooks and the dragon
  (`ignoreFrustumCheck`), and lightning (a weather effect).
- **Expected effect:** with a 70 degree field of view, most entities around a player are outside the frustum. In
  enclosed maps, many more are behind terrain. Each skipped entity saves its animation, its pose (12 floats per
  part), its instance records and its vertex work. Not measured in game.

Also in `EntityView`:

- Projectiles (snowballs, pearls, potions, fire charges, rockets) and the witch's pumpkin built a `new ItemStack`
  every frame. `ItemCatalog` caches looks per stack instance (decision 0015), so each frame missed that cache. Every
  4096 misses also cleared the identity map, which threw out the real entities' entries. They are now constants,
  and per-damage arrays for thrown potions.
- `stateStack` boxed its key and allocated a lambda on every call (minecart tiles, falling blocks). It is now a
  flat array.
- `System.getProperty` debug checks ran per entity per frame. They are now read once.

## Particles: records built per change, interpolated on the GPU

Before, every frame and for each of the four families drawn (particles.png blended and additive, explosion, block
debris), `ParticleRenderer` did two passes over all live particles: one counting, one interpolating in doubles,
sizing, mapping the cell and lighting into the stream through `ByteBuffer.put*`. That made 8 passes per frame, all
on the render thread.

Now:

- `ParticleSystem.writeRecords` writes one 48-byte record per drawn particle, grouped by family: the previous
  position, the motion to the current one (both float, relative to an origin near the camera), the size, age and
  lifetime, uv corners, the unlit color, and a word with the texture layer, light, size curve and lightmap flag.
  The uv words, the family and the word's constant bits are computed at spawn (and when the animation cell
  changes), so a rebuild reads no `ParticleType`.
- `ParticleSystem.generation` changes on every spawn, tick and clear. `ParticleRenderer` rebuilds the records only
  when it changed, so at most a few times per tick. Every other frame is one `memCopy` of the records plus the
  1 KiB lightmap.
- `particle.vert` interpolates, applies the size curve and multiplies by this frame's lightmap. The lightmap is read
  through a buffer reference, with the same integer truncation the CPU used. The fragment shaders are unchanged.
- Tests run through `ParticleRecords`, a Java mirror of `particle.vert`, so the old assertions now check what the
  shader computes. New tests cover the generation counter, lightmap lighting and precision near 30 million blocks.

JMH (`ParticleFrameBenchmark`; i3-8145U, Temurin 25.0.5, Linux 7.3.1 CachyOS; 1 fork, 2x1 s warm-up, 4x1 s
measured; mean ± 99.9% error, µs per frame):

| Particles | before (per frame) | now, unchanged frame | now, frame after a tick |
|---|---|---|---|
| 1 000 | 49.2 ± 3.3 | 1.40 ± 0.13 | 11.3 ± 4.1 |
| 4 000 | 201 ± 42 | 8.80 ± 1.6 | 49.5 ± 1.3 |
| 16 000 | 823 ± 187 | 44.6 ± 5.7 | 259 ± 18 |

`BaselineParticleFrame` is the old path, kept for this comparison. At 4 000 particles and 1 000 fps the render
thread spent about 200 ms per second on particles. It now spends about 9 ms, plus about 1 ms for 20 rebuilds.

**Precision:** positions are now interpolated in float relative to the origin, where the CPU used doubles relative
to the camera. The difference is far below a pixel and not visible, but output is not bit-identical to the old
build.

## World renderer

Nothing small was changed, as asked. The one large win left is **GPU occlusion culling**. The flood-fill walk is
conservative in open terrain, the usual PvP map, and every section it reaches is drawn. The candidate:

- a compute pass that tests each visible section's box against a depth pyramid built from the previous frame's
  depth, reprojected;
- survivors written to the indirect buffer, drawn with `vkCmdDrawIndexedIndirectCount` (Vulkan 1.2 core, the
  `drawIndirectCount` feature, gated per device);
- a second pass for sections that were hidden last frame and are now visible, so nothing pops in.

It was not built here. It was later built as a two-phase variant, off by default, in
[decision 0027](0027-gpu-occlusion-culling.md).

## Text

- `QuadRenderer` draws indexed quads from a shared static index buffer: 4 vertices per quad instead of 6. That is
  a third less writing and copying for every name tag glyph, shadow, border and beam quad. Batches over 16 384
  quads are drawn in parts with a vertex offset.
- `NameTagRenderer` computes the camera basis (four trigonometric calls) once per frame instead of per label. Its
  unicode pages live in arrays: `VanillaFont` takes an `IntFunction`, and `HashMap<Integer, …>::get` boxed the page
  number of every unicode glyph on every layout pass.
- `VanillaFont` looks style codes up in a table instead of `indexOf(toLowerCase(c))`. A test pins the table to the
  old lookup for ASCII. Non-ASCII characters keep the old path, because Character.toLowerCase maps the Kelvin sign
  to `k`.
- `Scoreboard.format` and `belowName` built a new string for every tagged player every frame. Both now remember
  their text until the scoreboard changes (its `version`).

## Java

- The client runs on the default G1 with no heap flags. For frame-time consistency, generational ZGC (sub-ms
  pauses) is worth measuring against G1 in game with `-Xlog:gc`. The RAM handoff measured ZGC at about 60 MB more
  RSS on the title screen. This is a trade-off between memory and latency, to decide with numbers, so the default
  was not changed.
- Packet decoding already runs on its own thread, and events are drained at tick rate, as in vanilla.
- The audit covered the entity, particle, label and frame-loop paths. It was not a review of all 99k lines.

## Replay foundation

### Architecture

Alkaline owns its network stack, so a replay keeps the **server's play packets as received**. Playback feeds them
back through the same decoder that drives the live game. That is exact by construction and needs no separate
replay model. The server never sends the viewer's own movement, so the client adds a **self-state record** per tick
(position, look, swing, held slot, flags).

Implemented (`modules/game`, package `alkaline.game.replay`):

- `ReplayFormat`: the `.akr` file. A header, then deflate-compressed blocks closed at 128 KiB or 5 s, each block
  header carrying its first and last record times. Then an uncompressed index (block offsets, times, markers) and
  a trailer. A recording cut short by a crash still reads every complete block.
- `ReplayWriter`: producers only copy and queue, on the network thread for packets and the game thread for self
  states and markers. One virtual thread encodes, compresses and writes, so neither the render thread nor the
  network thread touches the disk or deflate. Records are dropped, and counted, only if the writer falls 65 536
  records behind.
- `ReplayReader`: header, index or block scan, records from the block that reaches a time.
- `ServerSession.connect(…, tap)` installs the tap before the network thread starts, so Join Game and the first
  chunks are recorded.
- `PlaySession` records the self state at the end of every tick and closes the writer with the session.
- **Opt in for now:** `-Dalkaline.replay.dir=<folder>` records each join to `<time>_<server>.akr`. A real setting
  needs an explicit settings schema change, and a menu entry belongs with playback.

Tests: round trip of 30 s (packets, self states, a marker, order and times), seeking by block, a cut-short file,
self-state encoding. A file written by the Java writer reads correctly in the Rust kit.

### Next: playback, rewind and data screenshots (not built)

- **Playback:** a `ServerSession` variant whose packet source is a `ReplayReader` and whose sends go nowhere. It
  drives `PlaySession` and `GameView` as a live game, with a free camera and the viewer drawn from self states.
- **Smoother than Rewind:**
  - entities already interpolate at frame rate between ticks, and the viewer's self states get the same;
  - for seeking, the reader rebuilds by replaying packets fast with no rendering. Periodic world snapshots (chunks,
    entities, player list) written as their own record kind would bound that work;
  - playback renders at the display rate with a free camera, not tied to ticks.
- **Rewind** (always on, save the last N minutes): the current session is already being recorded, so a rewind
  opens the live file at now minus N. To keep only N minutes on disk, drop blocks older than the newest snapshot
  before the window.
- **Data screenshots:** a screenshot that saves the state as well as the pixels: the sections around the camera,
  the entities with their poses, the sky and time, as a small `.akr` with one snapshot record and a camera. It
  renders to PNG at once and can be opened later to move the camera. It reuses the snapshot record above.

### Video kit (`tools/replay-kit`, Rust, no dependencies)

Rust where the work is heavy per pixel or per frame, as asked. The Java client remains the only thing that renders
the game.

- `replay-kit info <file.akr>`: duration, blocks, markers. It reads only the uncompressed header, index and block
  headers.
- `replay-kit plan <project.akp> <plan.akpl>`: an edit (clips with speed, camera keyframes, output size, frame
  rate, sub-frames) compiled into a render plan with one camera and replay time per rendered frame.
  - **Camera paths:** a centripetal Catmull-Rom shape (no cusps, little overshoot) with monotone cubic timing
    (Fritsch-Butland).
  - A first version mapped time linearly per segment, and its velocity jumped at every keyframe; a test caught it.
    Velocity is now continuous at keys and the camera never backs up. Yaw takes the short way across 180 degrees.
- `replay-kit encode`: raw RGBA frames (stdin or a file) piped to ffmpeg (H.264, HEVC or AV1). With `--subframes N`
  it blends N renders per output frame into motion blur, over a 180-degree shutter. The blend is in linear light,
  because averaging sRGB bytes darkens moving edges.
- Checked: 14 unit tests. A 24-frame synthetic clip encoded with 2 sub-frames gave 12 H.264 frames, verified with
  ffprobe.
- **Missing:** the client's offline renderer that reads a plan, renders each frame at its replay time and camera,
  and writes the frames out. The kit's `encode` is the other end of that pipe.

## Not checked

- No in-game run: no 1.8.9 jar on this machine. Entity culling, the particle shader, indexed quads and replay
  recording were not seen on screen. No `screen-space-check` comparison was made.
- Entity culling exemptions are reasoned from vanilla's rules. A model that reaches more than a block past its box
  could clip at the screen edge.
- No GTX 10 series or older hardware was used.
