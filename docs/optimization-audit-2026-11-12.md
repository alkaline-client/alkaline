# Optimization audit — 2026-11-12

The strongest opportunities are removing synchronous asset work from play, batching world mutations, avoiding
empty-section work, reducing Compose pixel traffic, and narrowing invalidation. The algorithmic pass also found
quadratic texture lookup, repeated text layout and list sorting, unnecessarily broad entity queries, and repeated
scans during streaming and static translucency preparation.

This is a focused static review of the **current working tree, including its existing uncommitted changes**.
It covers the implemented Java game/client paths, Kotlin Compose integration, and Vulkan world/model rendering.
Unfinished modern/26.3 functionality, upstream reference trees, and speculative version infrastructure are excluded.
No implementation changes, builds, runtime benchmarks, GPU captures, or hardware qualification were performed.
Operation counts and memory examples below are calculations from the source, not measured frame-time improvements.

**Implementation status (2026-11-15).** Implemented in the working tree, with unit tests where noted; none is
benchmarked, run in game, or checked against OpenGL captures yet:
F02 (ordered batched block changes, identical-state skip, incremental height caches; equivalence test against
separate changes), F03 (empty-section mesh without fill or lighting; tests for the empty mesh and absent
sections), F04 (request tickets cancel departed jobs; superseded or departed meshes skip upload reservation),
F07 (reachability and conservative frustum test before chest posing), F10 (test), F11 (picking only: distance
prefilter before the ray test, randomized test against an unfiltered pick; no spatial index), F12, F13
(per-text layout cache; obfuscated text stays live, tested), F14 (tests for memo reuse and invalidation), F15
(test), F16 (boundary-difference window; randomized test against full recomputation). F04, F07, F12 and the
F13 cache itself live in classes that need a Vulkan device and have no unit tests. Open: F01, F05, F06, F08,
F09.

Priority **A** means a strong first implementation candidate; **B** means a substantial opportunity in the named
workload; **C** means a narrower algorithmic candidate to pursue when profiling shows that workload matters.
These priorities describe expected value, not bug severity. All proposed implementations remain unbuilt.

| ID | Priority | Opportunity | Main workload / benefit |
| --- | --- | --- | --- |
| F01 | A | Asynchronous runtime asset preparation and uploads | Asset-arrival frame-time spikes |
| F02 | A | Batched block mutations and incremental heightmaps | Explosions, digging, frequent block updates |
| F03 | A | Empty-section meshing fast path | Joining, flat maps, exploration |
| F04 | A | Cancel obsolete jobs and coalesce terrain uploads | Fast travel and repeated section changes |
| F05 | A | Compose damage rectangles and selective copying | High-resolution HUD and UI animations |
| F06 | A | Widget-specific HUD publication and clocks | Unnecessary UI work at tick rate |
| F07 | B | Conservative chest visibility culling | Chest-heavy maps and storage areas |
| F08 | B | Block texture arrays grouped by resolution | Mixed-resolution resource-pack memory and loading |
| F09 | B | Bounded mutable storage for animated textures | Animated entity/armor texture memory |
| F10 | A | Separate map pixel changes from decorations | Held/framed maps receiving marker updates |
| F11 | B | Entity spatial queries and shared visibility results | Crowded scenes, picking, shadows, labels |
| F12 | B | Constant-time model texture-slot lookup | Many distinct player skins or textures |
| F13 | B | Cache static name-tag layout | Crowded named scenes and mixed Unicode pages |
| F14 | B | Versioned HUD lists and bounded top-k selection | Large scoreboards and tab lists |
| F15 | C | Stable bucket ordering for static translucent meshes | Water/glass section builds |
| F16 | B | Incremental streaming-window maintenance | Moving at large render distances |

**F01 — Prepare runtime assets on workers and upload without draining the graphics queue.**

Sources: [EntityView.beforeFrame](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L380),
[ItemCatalog.build / icon](../apps/game-client/src/main/java/alkaline/clientapp/ItemCatalog.java#L406),
[VulkanUploader.submitAndWait](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanUploader.java#L302).

`beforeFrame` still reads and decodes images, composes layered textures, builds queued item meshes, and uploads
new resources on the render thread. HUD publication can also rasterize a previously unseen item icon through
`ItemCatalog.icon`. Static buffer uploads and staging-based texture uploads submit and call `vkQueueWaitIdle`.
Small textures on the optional host-image-copy path avoid that queue wait; startup's `batchUploads` already
reduces initialization waits. Runtime preparation and the remaining staging waits still sit between frames.

Give workers ownership of parsing/building state and publish immutable mesh, icon, and `TextureData` results
tagged with the asset generation. Record runtime copies in budgeted batches and reclaim staging only after the
relevant GPU submission completes. Increasing the number of assets processed per frame would increase the
possible hitch; the budget should include bytes and CPU time. The queue-draining concern follows
[Khronos's synchronization guidance](https://docs.vulkan.org/samples/latest/samples/performance/wait_idle/README.html).

Verify first encounters with many skins, new equipment, Unicode pages, and pack reloads; measure render-thread
preparation time and upload waits separately. Also exercise stale worker results after an asset-generation change.

**F02 — Apply bulk block changes once per section and maintain heights by affected column.**

Sources: [explosion application](../modules/game/src/main/java/alkaline/game/net/ServerSession.java#L778),
[ClientWorld.setBlock / setBlocks](../modules/game/src/main/java/alkaline/game/world/ClientWorld.java#L383),
[ClientWorld.height](../modules/game/src/main/java/alkaline/game/world/ClientWorld.java#L488),
[Relighter.changed](../modules/game/src/main/java/alkaline/game/world/Relighter.java#L49).

An explosion calls `setBlock` for every listed position. Each call clones 4,096 chars (8 KiB), bumps the column's
block version, marks meshes, and invokes/publishes relighting. A stale height cache rebuilds all 256 horizontal
entries, scanning downward for each one. An isolated underground change can therefore invalidate work for the
whole column. `setBlocks` already demonstrates cloning each affected section once within one packet.

For B mutations touching S sections, state copying can fall from **O(B × 4,096)** to **O(S × 4,096 + B)**.
Skip identical-state writes, preserve ordered mutation semantics, and batch publication and relighting where
equivalence is established. Maintain light and precipitation heights for changed `(x,z)` entries: changes below
an unchanged top need no downward scan; removing the top scans only that vertical column.

Compare final states, sky/block light, precipitation heights, mesh invalidations, and snapshot consistency for
explosions, torch removal, roof changes, and changes crossing section/column boundaries. Batching must preserve
lighting behavior rather than merely reduce the number of light updates.

**F03 — Return known-empty section meshes before lighting and face preparation.**

Sources: [SectionStreamer.reschedule](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/SectionStreamer.java#L103),
[ChunkMesher.mesh](../modules/renderer/src/main/java/alkaline/renderer/world/ChunkMesher.java#L241),
[GameView.Source](../apps/game-client/src/main/java/alkaline/clientapp/GameView.java#L1204).

The live streamer schedules the full 0–15 section range for each column. `ChunkMesher` performs brightness
preparation over the 20³ padded volume, resolves 4,096 cells, executes six face-plane passes, and computes
visibility even when the section's own cells are all air. The separate generic `SectionMesher` has its own
heuristics; they do not optimize this live `ChunkMesher` call path.

Maintain a non-air count or equivalent occupancy summary in immutable section snapshots. A known-empty
interior can return zero geometry and `ALL_CONNECTED` visibility without reading its lighting halo or running
face generation. Keep the logical section registered so visibility can pass through it, and preserve later
invalidation when previously unknown/empty data receives blocks. This reduces worker work and queue latency.

Measure empty-heavy joins and movement with the live mesher. Check transitions from empty to occupied and back,
halo changes, and missing-column arrival; an empty section must never become an occlusion barrier.

**F04 — Cancel departed work and keep only the newest queued mesh per section.**

Sources: [section departure](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/SectionStreamer.java#L120),
[Job.run](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/SectionStreamer.java#L244),
[WorldRenderer.submit / prepareUploads](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/WorldRenderer.java#L701).

Leaving the radius removes resident sections but does not cancel their queued jobs. Jobs check shutdown and
generation, then fill and mesh; `drain` rejects unwanted results afterward. Invalidations already coalesce while
a remesh waits to start, but meshes accepted into `WorldRenderer.waiting` enter a FIFO that can retain several
successive versions of one section. Removed sections can also reach upload allocation/copy before `install`
discards them.

Use thread-safe section request tokens to reject obsolete jobs before filling and again before publishing.
Carry freshness through the upload queue and replace older pending versions before reserving geometry or
copying bytes. Preserve the most recent completed mesh while its replacement is pending. This removes work
that cannot contribute to the displayed world and reduces upload backlog and transient memory.

Stress rapid movement, teleports, leave-and-reenter cycles, option changes, repeated updates, and failed frame
acquisition. Check `settled`/unfinished accounting and ensure a late result cannot resurrect obsolete geometry.

**F05 — Compare Compose pixels before copying and carry two-dimensional damage.**

Sources: [ComposeLayerHost.render](../modules/renderer/src/main/kotlin/alkaline/renderer/vulkan/ui/ComposeLayerHost.kt#L525),
[changedRows](../modules/renderer/src/main/kotlin/alkaline/renderer/vulkan/ui/ComposeLayerHost.kt#L341),
[VulkanDynamicTexture.record](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanDynamicTexture.java#L134).

Every rendered UI image is copied in full into a publication buffer before row comparison. Unchanged rows can
require a full-width scan; changed rows are copied into the previous-image cache and uploaded at full width.
A small element changing on the left can therefore transfer whole rows across the display.

At 3,840 × 2,160 BGRA8, one full copy is **33,177,600 bytes / 31.64 MiB**. At 60 UI refreshes per second that
copy alone moves **1.85 GiB/s of payload**, excluding read/write traffic accounting, rasterization, comparisons,
and later copies. Compare against the Skia pixmap before copying, pack changed rectangles, and extend uploads
and compositing to use rectangles. A first step can retain the existing rasterizer and remove the unconditional
full publication copy; avoiding full raster work would need a further damage/layer design.

Preserve pending damage when frames are superseded or acquisition fails. Test moved/removed widgets, transparent
clears, shadows, resizing, odd widths, dropped UI frames, and changing glass bounds with exact pixel comparisons.

**F06 — Publish display state per widget and keep clocks local to active animations.**

Sources: [HudBridge.frame](../apps/game-client/src/main/kotlin/alkaline/clientapp/HudBridge.kt#L125),
[ClientApp.publishHud](../apps/game-client/src/main/java/alkaline/clientapp/ClientApp.java#L847),
[GameHud](../modules/ui/src/main/kotlin/alkaline/ui/hud/Hud.kt#L108),
[ComposeLayerHost command handling](../modules/renderer/src/main/kotlin/alkaline/renderer/vulkan/ui/ComposeLayerHost.kt#L498).

`HudFrame.tick` changes every tick, so the whole-frame equality check cannot suppress normal tick publication.
Each HUD module receives that complete frame. UI commands also set the host's `dirty` flag, causing a raster
when due even if no visible output changed. Building the snapshot additionally prepares inventory counts,
equipment, and other values whether their modules are enabled or visible.

Give widgets the fields they display and cache independently versioned sections of HUD state. Publish only
visible display changes; advance chat fading, potion countdowns, the clock, and similar time-dependent widgets
at the rate they require while active. Keep precise game values available for game/plugin consumers. Narrowing
state reads and invalidation follows [Compose's performance guidance](https://developer.android.com/develop/ui/compose/performance/bestpractices).

Measure bridge construction, composition, layout, raster, and upload separately. Check an idle HUD, hidden modules,
expiring chat, title fades, input feedback, and inventory interactions; reducing update frequency must not add lag.

**F07 — Cull chest models using conservative bounds before posing/submission.**

Sources: [EntityView.render chest iteration](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L710),
[renderChest](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L950).

Every tracked chest is visited each frame. A chest within 64 blocks undergoes neighbor queries, pose work,
matrix streaming, and model submission even when behind the camera. Ordinary entities already use section
reachability and frustum checks; chest submission currently has only the distance check.

First add a conservative frustum rejection. Bounds must include both halves of a double chest and its opening
lid. Section-based rejection needs to consider every section intersected by those bounds. Section buckets can
also avoid walking distant chests and can share infrastructure with F11. This saves model work in chest-heavy
scenes while keeping the existing instanced draw path.

Compare views at frustum edges, section boundaries, all chest facings, trapped/ender chests, and moving lids.
Measure CPU pose/submission time and submitted instances with many chests behind and beside the camera.

**F08 — Store block art in texture arrays grouped by resolution.**

Sources: [WorldRenderer.loadTextures](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/WorldRenderer.java#L357),
[LayerSizing](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/LayerSizing.java#L7).

The two arrays are split by layer capacity and each uses one shared image size. Small textures are resampled
to that size alongside larger art and animation frames. A 16 × 16 layer expanded to 128 × 128 uses **64 times**
its original level-zero storage. The 512 px / 256 MiB caps bound amplification but still permit substantial waste.

Bucket textures by compatible resolution and retain texture-id-to-array/layer indirection. Memory then follows
the sum of the individual size classes instead of the largest/common size times every layer. This also reduces
CPU resampling, mip generation, and initial uploads. Preserve array limits and explicitly query/enable any new
optional descriptor features; a small fixed binding scheme is another design to evaluate.

Check mixed 16/32/128 px packs, non-power-of-two art, animation frames, connected textures, particles, and damage
overlays. Preserve mip/LOD, alpha-coverage, and wrapping semantics: a memory improvement alone does not establish
pixel equivalence. This is also an outstanding opportunity in the earlier code review.

**F09 — Bound animation memory independently of the number of composite looks.**

Sources: [Animated storage](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L119),
[EntityView.animate](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L489),
[TextureAnimations.Target.compose](../modules/renderer/src/main/java/alkaline/renderer/texture/TextureAnimations.java#L177).

Each animated target retains up to 256 complete GPU textures, one per encountered composite state. At 512²
RGBA8, 256 cached looks consume **256 MiB of texel payload for one target**, before the base image and resource
overheads. Multiple animated regions can produce many distinct composite states. New states also require
composition, image allocation, descriptors, and uploads; after the cap, unseen looks retain the previous image.

Use a small synchronized set of mutable images and update changed animation regions. Keep exact CPU-composed
bytes initially, so interpolation rounding is preserved, and reclaim/reuse resources only after their GPU reads
finish. Prefer a bounded patch/upload budget to caching an entire texture for every state.

Measure long-running multi-region animation packs, memory growth, allocation counts, and update costs. Validate
interpolation, emissive mappings, skipped updates, and all frames beyond the old 256-state limit.

**F10 — Separate map decoration updates from pixel texture invalidation.**

Sources: [MapStore.apply](../modules/game/src/main/java/alkaline/game/world/MapStore.java#L46),
[MapView.beforeFrame](../apps/game-client/src/main/java/alkaline/clientapp/MapView.java#L62),
[MapTest](../modules/game/src/test/java/alkaline/game/world/MapTest.java#L56).

`MapStore.apply` increments `Data.version` for every packet, including `columns == 0` packets that replace only
decorations. `MapView` uses that version to rebuild the entire 128² RGBA image and create a new GPU texture for
a requested map. Markers are already drawn separately from the pixel texture. The current test explicitly expects
the version to advance on a decoration-only update, so this invalidation contract needs an intentional change.

Introduce a pixel revision distinct from decoration/general revisions. Marker-only updates should perform
**zero map-pixel conversion or texture upload**. For real pixel patches, accumulate changed rectangles until the
renderer consumes them and update a persistent texture. This changes pixel work from full **O(128²)** conversion
per update to work proportional to the changed area, with no pixel work for decoration-only packets.

Check marker motion/removal, identical patches, overlapping patches before one frame, first initialization,
resource-pack color changes, and maps shown simultaneously in hand and frames. Preserve marker rendering while
asserting that its updates do not create pixel textures.

**F11 — Query entities spatially and reuse conservative visibility decisions within a frame.**

Sources: [EntityPicker.pick](../modules/game/src/main/java/alkaline/game/entity/EntityPicker.java#L34),
[EntityView.render](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L691),
[EntityView.culled](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L1032),
[EntityTracker](../modules/game/src/main/java/alkaline/game/entity/EntityTracker.java#L21).

Picking scans every tracked entity for a ray with only 3/6 blocks of reach. Shadows, models, and labels each
walk entity collections and can repeat interpolation and visibility tests. Relationship sets such as fishing
hook owners and ridden vehicles are also reconstructed at frame rate despite being game-state relationships.

Maintain section/cell buckets on spawn, removal, and movement. Query the short ray's bounds for picking and
candidate sections for rendering, then retain exact hit tests and per-pass rules. Cost can become proportional
to touched buckets and candidates instead of all tracked entities. Cache the common conservative visibility
result once per frame; shadow/tag rules still run independently. Update relationship indexes on game changes.

The index has maintenance and memory costs, so measure sparse and crowded scenes. Use swept bounds spanning
interpolation endpoints and account for large entities, teleports, section crossings, hanging art, the viewer,
vehicles, dragons, lightning, and fishing lines. Preserve picking ties and existing render order.

**F12 — Replace linear model texture-slot search with identity lookup.**

Sources: [ModelRenderer.textureSlot](../modules/renderer/src/main/java/alkaline/renderer/vulkan/model/ModelRenderer.java#L605),
[instance queueing](../modules/renderer/src/main/java/alkaline/renderer/vulkan/model/ModelRenderer.java#L381).

Each instance linearly searches the frame's list of distinct textures. For I instances and U distinct textures
this can cost **O(I × U)**, approaching quadratic behavior when textures are mostly unique. The first occurrences
of 1,000 distinct textures alone perform **499,500 identity comparisons** before repeated uses are considered.
This runs before the existing instance sorting and batching, so instancing does not remove the lookup cost.

Keep the ordered texture list and add a reusable identity-to-slot map, or renderer-owned frame-stamped slot
metadata. Assign slots in the same first-use order to preserve sort keys and grouping. Expected lookup work
becomes **O(I)**; no descriptor-indexing feature or rendering redesign is needed for this CPU change.

Benchmark 1/16/128/1,024 distinct textures with armor and emissive layers. Include tiny batches to detect map/reset
overhead, and compare emitted instance groups. This is a scaling fix, with lower value in scenes using few textures.

**F13 — Cache static name-tag layout and page runs.**

Sources: [NameTagRenderer.label / text](../apps/game-client/src/main/java/alkaline/clientapp/NameTagRenderer.java#L190),
[VanillaFont.layout](../modules/renderer/src/main/java/alkaline/renderer/font/VanillaFont.java#L147).

Each label recomputes its width. Each text pass lays out the entire string once per encountered atlas page,
discarding glyphs belonging to other pages. Standing labels repeat this for faint and depth-tested text. For
length L and P pages, parsing/layout work is approximately **O(P × L)** per text pass even when the text is unchanged.

Cache bounded label-local glyph positions, style/color semantics, solid bars, width, and page runs by text and
font/page generation. Continue applying the moving camera basis/origin each frame. This removes repeated parsing
for static tags and makes mixed-page preparation one pass when a cache entry changes. Preserve current glyph,
bar, label, and depth-pass ordering; broad regrouping of translucent labels could change blending.

Obfuscated `§k` text uses randomness inside `VanillaFont.layout`; retain its dynamic path instead of freezing
it in the cache. Test formatting, Unicode pages arriving late, font reloads, sneaking tags, scoreboard changes,
and overlapping labels. Measure parsing/layout separately from vertex writes and draw calls.

**F14 — Cache derived HUD lists by owner/version and select only the required top k.**

Sources: [HudBridge sidebar construction](../apps/game-client/src/main/kotlin/alkaline/clientapp/HudBridge.kt#L74),
[tab-list construction](../apps/game-client/src/main/kotlin/alkaline/clientapp/HudBridge.kt#L121),
[Scoreboard.sidebar](../modules/game/src/main/java/alkaline/game/state/Scoreboard.java#L214),
[PlayerList.sorted](../modules/game/src/main/java/alkaline/game/state/PlayerList.java#L81).

Every HUD snapshot requests a sidebar that copies/sorts all eligible entries before retaining at most 15.
While Tab is held, all players are copied/sorted before retaining at most 80. Both owners already expose
versions, but these derived lists are rebuilt even when their inputs did not change.

Cache by owner identity and version, including scoreboard/team state that affects text and tab order. Reuse
already-built HUD rows as well. The first benefit is removing repeated **O(N log N)** work between changes.
For large lists that change frequently, use bounded top-k selection: **O(N log k + k log k)** with k = 15/80.
Measure before adding more elaborate maintained ordering; small lists may favor the existing simple sort.

Preserve comparator behavior, case handling, equal-key stability, hidden `#` entries, spectator order, team
changes, and session switches. A broad version can safely invalidate initially; split ordering/presentation
versions later only if frequent ping or unrelated scoreboard changes defeat reuse.

**F15 — Use stable counting buckets for the static translucent build order.**

Sources: [ChunkMesher.orderTranslucent](../modules/renderer/src/main/java/alkaline/renderer/world/ChunkMesher.java#L1934),
[existing runtime TranslucentSorter](../modules/renderer/src/main/java/alkaline/renderer/world/TranslucentSorter.java#L9).

The static build path scans all Q translucent quads for each of 2 sides × 16 planes: **32Q selection tests**,
followed by geometry copying. Its ordering key has exactly 32 possible values. Runtime camera-dependent
translucency sorting already uses counting buckets and does not need a replacement comparison sorter.

Count the static side/plane keys, prefix-sum their ranges, and stably scatter the existing quad payloads in
the same order. Selection work becomes a few linear passes plus 32 bucket entries. Both algorithms are O(Q)
because the section size is fixed; this is a material pass-count reduction in one build stage, not an
asymptotic improvement or an established overall FPS gain.

Compare complete vertex payloads byte for byte for all three axes, both sides, repeated keys, overlays, and
different planes. Profile water/glass section builds before prioritizing this over F01–F06.

**F16 — Maintain a moving streaming window by its boundary difference.**

Source: [SectionStreamer.reschedule](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/SectionStreamer.java#L103).

Every center-column movement clears and reconstructs the whole desired disk across all vertical sections,
then scans all requested sections to discover departures. The bookkeeping costs **O(R² × H)** per recenter,
where R is radius and H section height, even for a one-column step whose changed boundary is **O(R × H)**.

Precompute the integer disk for each active radius and its entering/leaving offsets for unit movements. Apply
those boundary differences for normal movement; retain a full rebuild for teleports, radius changes, and
meshing-option changes. Combine this with F04 so departed jobs are invalidated and retained queued work has
appropriate priorities. Preserve the current `dx² + dz² <= R² + R` inclusion rule exactly.

Measure recenter spikes and allocation rate at larger distances, not only average frame time. Compare desired,
requested, and removed section sets against the existing full recomputation across random paths, diagonal steps,
teleports, negative coordinates, and option changes.

Further architectural experiments should follow profiles. The current visibility walk is invalidated by
camera/frustum changes, so separating cached connectivity reachability from per-frame frustum filtering is a
candidate for moving-camera CPU cost, with possible extra traversal/overdraw. The scalar cube-face path could
also use occupancy masks to reject hidden faces in bulk while preserving the existing AO/CTM/model rules. Neither
is established as faster here. Avoid replacing smooth-lighting geometry with shader-sampled AO without proving
the exact interpolation and output: the existing conservative merge rule protects visual parity.

GPU memory allocation also deserves measurement after F01/F08/F09.
[Images](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanImage.java#L118) and
[buffers](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanBuffer.java#L113) allocate their
own Vulkan memory, and [GeometryPool](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/GeometryPool.java#L132)
first-fit searches free ranges linearly despite already suballocating geometry pages.
Pool native allocations or index free ranges by size if allocation/fragmentation profiles justify it. Likewise,
compare direct mapped-stream reads with copies into device-local dynamic buffers on target discrete GPUs before
changing the current path. [Khronos's memory guide](https://docs.vulkan.org/guide/latest/memory_allocation.html)
explains suballocation and discrete/UMA transfer differences; it does not establish the best choice for Alkaline.

Existing work to retain: indirect terrain draws, geometry suballocation and completion-based frees, greedy cube
merging, clamped-cell counting-sort translucency, shared model skeletons, instanced particle records, general
entity culling, partial/cached glass blur, and HUD row uploads. GPU occlusion culling already exists behind its
opt-in switch. [Decision 0027](decisions/0027-gpu-occlusion-culling.md) records an open-view regression on its test
machine, so enabling it globally is not a new optimization finding. Connected-texture candidate lists are built
in `BlockPalette`; the full rule-list scan is not repeated for every live face.

Validation should start with deterministic operation/behavior checks for F02/F04/F10/F12/F14/F15/F16, then real
scenes for costs that depend on rendering. Add live `ChunkMesher` cases: the checked-in
[SectionMesherBenchmark](../modules/renderer/src/jmh/java/alkaline/renderer/world/SectionMesherBenchmark.java)
benchmarks the separate generic mesher and cannot establish an improvement to live Minecraft meshing.

Use sparse and crowded PvP scenes, empty-heavy streaming, block/explosion churn, held/framed maps with decoration
updates, chest-heavy areas, mixed-resolution and animated packs, and idle/animating HUDs at 1080p and 4K. Include
moving-camera runs and record GPU/model, driver, OS, CPU/JDK, resolution, scene, settings, sample duration,
p50/p95/p99 frame times, allocation rate, retained memory, upload bytes/waits, and relevant queue depths. Windows
and Linux need their own checks. NVIDIA GTX 10 Series and older, inclusive, remains the target range; a newer
development GPU does not qualify it. Vulkan 1.3 remains required today; do not build the unscheduled 1.1 mode.

For graphics changes, compare supplied deterministic Vulkan captures against matching original OpenGL captures
using [apps:screen-space-check](../apps/screen-space-check/README.md). Every decoded RGBA difference fails; retain
identical scene state, dimensions, origin, encoding, and alpha conventions. Old-versus-new Vulkan captures are
useful supplementary checks but do not establish original OpenGL parity. No such captures were supplied or run
for this audit. Documentation links/line references and whitespace are checked separately from runtime behavior.
