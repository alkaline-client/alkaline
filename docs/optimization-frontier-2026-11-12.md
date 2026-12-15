# Alkaline optimization frontier — 2026-11-12

**Judgment: Alkaline has several first-class architectural ingredients, but first-class overall performance
has not been established, and there is no defensible evidence that it leads Minecraft clients.** Its ownership
of the game/render boundary creates substantial opportunities. The remaining avoidable work, runtime stalls,
and limited comparative validation prevent a stronger conclusion today.

This extends the [first optimization audit](optimization-audit-2026-11-12.md). It examines the current dirty
working tree, the local FPSMaster Edge reference, and primary upstream documentation/source. Unfinished modern
26.3 gameplay is excluded from both the audit and the judgment. Missing modern functionality is not counted as
an optimization failure. No production implementation was changed, game benchmark run, or GPU capture produced.
The small independent probes described below verify mathematical properties only.

Here, “novel” means a new application or a more developed architectural proposal for Alkaline. Most underlying
techniques are established; this report does not claim to invent new rendering research. Every proposed speedup
still needs an Alkaline implementation and measurements on the relevant hardware.

**Implementation status (2026-11-15).** In the working tree, unmeasured: N02 (per-frame-slot device copies of
particle records, refreshed only on a new generation; stream fallback; no unit test, it needs a Vulkan device),
N05 in part (light-only changes no longer trigger chest scans; relit sections re-mesh only neighbours whose
two-block halo reaches the changed cells; both tested in `ClientWorldTest`), N10 in part (persisted
`VkPipelineCache`, header- and checksum-validated, saved at shutdown, tested; asset product caching not
started). The other proposals are not started.

**Where Alkaline stands**

| Area | Source evidence | Assessment |
| --- | --- | --- |
| Terrain submission | Packed 16-byte vertices, greedy cube merging, directional face ranges, indirect draws, geometry suballocation, completion-based reclamation | Competitive foundations; a Vulkan API label alone establishes no lead |
| Models | Static geometry, vertex-shader transforms, instance grouping, armor sharing its wearer's skeleton | Strong architecture; hidden-part vertex work and remaining CPU submission costs deserve attention |
| Particles | Records rebuilt on generation changes; interpolation and lighting in the vertex shader | Strong division of work; unchanged records are still copied into each frame |
| Visibility | Cached section walk, entity frustum/reachability checks, optional two-phase terrain GPU occlusion | Substantial existing work; cost and benefit remain scene/device dependent |
| Presentation/input | GPU slot wait before input sampling, present-wait support, adaptive V-Sync pacing | Good latency-oriented design; notification timestamps do not replace end-to-end latency measurements |
| Java game/update work | Background decoding and immutable section publication, but broad invalidations and repeated work identified in the first audit | Mixed; frame-time consistency has significant headroom |
| Compose integration | Dedicated UI thread, asynchronous publication, changed-row uploads and cached glass work | Useful isolation; full-scene CPU raster/publication still matters at high resolution |
| Evidence | Focused JMH, synthetic occlusion checks and documented limitations | Useful component evidence; insufficient for a client-wide ranking |

Relevant implementations: [terrain](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/WorldRenderer.java),
[models](../modules/renderer/src/main/java/alkaline/renderer/vulkan/model/ModelRenderer.java),
[particles](../modules/renderer/src/main/java/alkaline/renderer/vulkan/particle/ParticleRenderer.java),
[input loop](../apps/game-client/src/main/java/alkaline/clientapp/ClientApp.java#L622),
[V-Sync pacer](../apps/game-client/src/main/java/alkaline/clientapp/VsyncPacer.java), and
[UI host](../modules/renderer/src/main/kotlin/alkaline/renderer/vulkan/ui/ComposeLayerHost.kt).

The baseline is not exclusively old immediate-mode Minecraft. The inspected
[Sodium section manager](https://github.com/CaffeineMC/sodium/blob/dev/common/src/main/java/net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.java)
already contains asynchronous culling, separate graph/list invalidation, and build/upload cost estimators.
[Its compact terrain format](https://github.com/CaffeineMC/sodium/blob/dev/common/src/main/java/net/caffeinemc/mods/sodium/client/render/chunk/vertex/format/impl/CompactChunkVertex.java)
uses 20 bytes per vertex; Alkaline's 16-byte format carries different precision/data, so the smaller stride is
not a performance comparison. [VulkanMod](https://github.com/xCollateral/VulkanMod) is another Vulkan terrain/entity
renderer. Mojang's [GDC 2026 RenderDragon presentation, slides 9–10](https://media.gdcvault.com/gdc2026/Slides/Fairfield_AJ_ModernizingTheRenderingOfMinecraft.pdf)
describes separating gameplay requests from rendering and compiling shader assets outside the game. These are
architectural reference points, not equivalent workloads or benchmark opponents.

[Nvidium](https://github.com/MCRcortex/nvidium) requires Turing / GTX 1600 or newer according to its README.
That is outside Alkaline's GTX 10 Series **and older** support ceiling. Its performance cannot set the acceptance
bar for that hardware range, and its hardware-specific path is not a suitable mandatory Alkaline design.
Closed clients cannot be ranked from their advertising or features lists either. A controlled 1.8.9 comparison
is required before claiming Alkaline beats FPSMaster, Lunar, Badlion, or another client.

**What FPSMaster contributes, and what does not transfer**

The inspected tree is `reference/FPSMaster-Edge-main`. Its [README](../reference/FPSMaster-Edge-main/README.md)
identifies a Forge 1.8.9 client; the rendering source uses LWJGL OpenGL. Its
[license file](../reference/FPSMaster-Edge-main/LICENSE) contains GPL version 3. It was read as upstream reference
material: no reference file was edited, no source transplanted, and no FPSMaster program/build script executed.

Its most useful contribution here is its [performance campaign archive](../reference/FPSMaster-Edge-main/docs/performance/index.md),
especially the [closing report](../reference/FPSMaster-Edge-main/docs/performance/report.md) and
[raw results](../reference/FPSMaster-Edge-main/benchmark/RESULTS.md). Reported results are third-party observations,
not independently reproduced measurements. The archive itself warns that experiments crossed an RTX 5060 Laptop
and a Radeon 610M, and that some instrumentation fixes overturned earlier conclusions.

| Observation from FPSMaster | Applicable lesson for Alkaline | Limit on transfer |
| --- | --- | --- |
| Cached item submission reduced a CPU section without improving whole-frame time | Measure whether saved work lies on the frame's critical path | Its OpenGL driver behavior does not price Alkaline's Vulkan instance stream |
| Geometry removal helped particular recorded scenes; splitting draws did not show a gain/loss there | Separate command count, geometry, fragment work, and bandwidth with controlled experiments | “Only fewer triangles matter” is not a universal GPU or API rule |
| Occlusion-rate adaptation alone lost on a sparse PvP workload | Account for absolute saved cost as well as the fraction hidden | Its query cost, thresholds, timings and defaults do not transfer |
| “Feature never ran” initially resembled “feature has no effect” | Count eligibility, executions, rejections, cache hits and resulting work | Counters still need matching workloads and end-to-end timings |
| Benchmark windows/camera paths and cold sample pages contaminated results | Pin state/time, counterbalance runs, pre-touch measurement storage, run duplicate baselines | Preserve and label real gameplay hitches; do not filter them into a claimed win |
| Fast upload improved loading, while other loading stages were larger | Time decode, compilation, mipmaps, allocation and upload separately | Loading improvements do not establish higher steady-state FPS |

Three source details rule out directly adopting some of its rendering policies:

- [Visible-list reuse](../reference/FPSMaster-Edge-main/src/main/java/top/fpsmaster/forge/mixin/RenderGlobalMixin_ReuseVisibleList.java)
  uses position/rotation thresholds and a 200 ms refresh ceiling. Those thresholds alone do not prove that no
  newly visible geometry is omitted. Alkaline needs conservative candidate coverage, not an age-based argument.
- [Entity culling](../reference/FPSMaster-Edge-main/src/main/java/top/fpsmaster/utils/render/culling/EntityCulling.java)
  polls asynchronous queries and retains visibility verdicts. An old hidden result cannot certify current
  invisibility after camera/entity/occluder motion. Its player/tag exemptions and delayed policy are not an exact
  visibility solution for Alkaline.
- [Screenshot comparison](../reference/FPSMaster-Edge-main/benchmark/compare-shots.py) converts to RGB, permits a
  channel delta of 8, and permits a nonzero differing-pixel fraction that can grow with the null control.
  Alkaline's required deterministic OpenGL-versus-Vulkan check compares decoded RGBA exactly. FPSMaster's
  reported screenshot passes do not meet that requirement.

The conclusions about its fine-grained OpenGL timer brackets are also local observations. They do not make
Vulkan timestamps unusable. Alkaline already has a
[query pool and delayed completed-slot reads](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanRenderer.java#L1579).
Use appropriately scoped timestamps and whole-frame checks; account for overlapping stages and instrumentation
overhead, as explained in the [Khronos timestamp sample](https://docs.vulkan.org/samples/latest/samples/api/timestamp_queries/README.html).

**New experiments worth pursuing**

“Prototype” below means a concrete next experiment, not a promised gain. Order the work by a matching profile;
the first audit's render-thread stalls and invalidations remain important even alongside these proposals.

| ID | Proposal | Initial disposition | Main cost to test |
| --- | --- | --- | --- |
| N01 | Cached index variants for visible model parts | Strong prototype candidate | Model vertex/primitive work versus batch fragmentation |
| N02 | GPU-resident particle generations | Prototype in particle-heavy scenes | Repeated host writes, transfer/fetch placement |
| N03 | Exact compact records for eligible rectangular quads | Prototype after measuring eligible share | Geometry memory/bandwidth versus shader decoding |
| N04 | Semantic bitmask prefilter for cube faces | Strong live-mesher prototype candidate | Hidden-face preparation and dense section builds |
| N05 | Dependency-specific revisions and relight damage | Strong prototype candidate | Invalidated sections, chest scans, remeshing/upload amplification |
| N06 | Cost/deadline-aware background work admission | Prototype with streaming/update traces | Tail frame time versus visible-world freshness |
| N07 | Cost-weighted occlusion and current-frame entity filtering | Profile first; higher integration cost | Saved GPU work versus probes, barriers and compaction |
| N08 | Factor topology traversal from current-view filtering | Prototype if moving-camera traversal is costly | Cached graph reuse versus larger candidate sets |
| N09 | Retain bounded UI raster layers on the GPU | Later architecture experiment | Whole-scene raster/copy cost versus layer/composition overhead |
| N10 | Persist compiled assets and driver pipeline cache | Loading/hitch experiment | Repeat resource-pack preparation and pipeline creation |
| N11 | Propagate known light contributions instead of recomputing neighbourhood maxima | Profile after F02/N05 | Light-cell visits, lookups and repeated propagation |

There is no single hardware ordering for these experiments:

| Observed device/workload property | Direction to investigate | Reason the alternative may win |
| --- | --- | --- |
| Discrete GPU; current stream lands in host memory | N02 retained device-local generations and fewer recurring writes | Staging overhead can dominate small updates; inspect the selected memory type rather than infer it from the GPU name |
| UMA with shared memory bandwidth pressure | F05/F06/N02 reducing raster/copy traffic and repeated host writes | An additional device-local staging copy can consume more shared bandwidth than direct mapped access |
| Vertex/primitive processing dominates | N01 reduced index variants; N07 conservative geometry rejection | Variant groups, probes and pass transitions can cost more in sparse scenes |
| Geometry fetch/upload or VRAM pressure dominates | N03 compact records and F08/F09 bounded texture storage | Decode ALU, alignment and less coherent fetches can erase compact-format gains |
| CPU traversal/build work dominates | N04/N05/N08; N06 only with freshness limits | Mask setup, broader candidate sets or scheduling bookkeeping may cost more than the work removed |
| High-resolution UI/fragment cost dominates | N09 retained UI regions, then measure raster and composition separately | More layers/draws and alpha blending may become the replacement bottleneck |

These are hypotheses about measured properties, not GPU-brand presets. Driver/API behavior, cache size, memory
placement and scene composition can change the answer even inside one hardware family. Preserve an independently
measured simple path when a more elaborate path loses; make optional Vulkan feature dependencies explicit.
Vulkan 1.3 remains the current requirement. None of these proposals schedules or implements the future 1.1 mode.

**N01 — Eliminate hidden model parts before vertex processing.**

[ModelMesher](../modules/renderer/src/main/java/alkaline/renderer/model/ModelMesher.java#L75) bakes all boxes.
[ModelRenderer.flush](../modules/renderer/src/main/java/alkaline/renderer/vulkan/model/ModelRenderer.java#L462)
draws the model's full index count. [model.vert](../modules/renderer/src/main/resources/alkaline/renderer/vulkan/shaders/model.vert)
loads the part matrices and collapses hidden parts; their indexed vertices still enter the vertex-processing
path. [The glint shader](../modules/renderer/src/main/resources/alkaline/renderer/vulkan/shaders/model_glint.vert)
also handles hidden parts after submission.

Bake a small set of index variants for common visibility masks, sharing the existing vertex buffer and skeleton.
Include the variant in instance grouping. Armor is a bounded first case: the
[biped model](../modules/renderer/src/main/java/alkaline/renderer/model/EntityModels.java#L238) has seven single-box
parts; [armor selection](../apps/game-client/src/main/java/alkaline/clientapp/EntityView.java#L1740) enables
2/3/3/2 parts for helmet/chestplate/leggings/boots. Four ordinary pieces currently submit 28 boxes,
**336 triangles**. Their selected parts contain ten boxes, **120 triangles: 64.29% fewer armor triangles** per
base pass. This excludes body/items and repeated leather/glint passes; it is not a whole-frame percentage.

This preserves Alkaline's existing shared-skeleton advantage. Do not emit one draw per part or cache every
possible 64-bit mask. Start with the four armor masks, use a bounded fallback, and retain primitive order inside
each variant. Check glint, dyed overlays, children, invisible armor stands and special masks. More variant groups
can increase CPU/draw overhead, so measure GPU vertex work and whole-frame time across small and large crowds.

**N02 — Keep a particle generation in GPU storage until it changes.**

[ParticleRenderer.draw](../modules/renderer/src/main/java/alkaline/renderer/vulkan/particle/ParticleRenderer.java#L105)
rebuilds CPU records only on generation changes, then `memCopy`s every record into the frame stream on every
draw. The shader already accepts interpolation/origin changes independently. Move these stable records to a
generation-owned buffer allocation, upload on generation change, and draw it until superseded. Reclaim old
allocations after their last GPU use; carry the generation's origin and family ranges with it.

At 16,000 particles × 48 bytes, the record payload is 768,000 bytes. At 240 rendered frames/s, copying it each
frame writes 184.32 MB/s of payload; 20 changed generations/s would write 15.36 MB/s. These are decimal byte-rate
calculations, excluding lightmap data and extra generations caused by spawning. A per-frame-slot design may
copy each generation more than once. Neither calculation includes the GPU's per-frame reads, which remain.

Choose placement deliberately. Device-local storage with staged updates may help discrete GPUs; mapped shared
storage can avoid an unnecessary copy on UMA. Alkaline's
[stream buffer](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanStreamBuffer.java)
already prefers host-visible device-local memory when available. Compare against that actual selected heap,
not an assumed PCIe path. The [Khronos memory guide](https://docs.vulkan.org/guide/latest/memory_allocation.html)
explains the distinction. Validate spawning between ticks, origin rebasing, generations outliving frame slots,
family order and texture changes. An empty/light particle workload is unlikely to justify much complexity.

**N03 — Encode eligible terrain rectangles once instead of storing four complete vertices.**

[ChunkMesh](../modules/renderer/src/main/java/alkaline/renderer/world/ChunkMesh.java) stores 64 bytes per quad.
Greedy rectangles repeat material and, when uniform, color/light across their four corners. A specialized
record can store a rectangle's integer origin/extents, face, UV endpoints/orientation, triangle orientation,
texture and shared attributes. A vertex shader can reconstruct the same four packed-vertex values, using
vertex pulling through buffer addresses that Alkaline already uses elsewhere.

A restricted field budget fits **186 bits in 24 bytes**: origin 42; two extents 28; face 3; UV symmetry 3;
corner rotation 2; texture 16; four UV endpoints 52; RGB 24; block/sky light 16. This is a feasibility budget,
not a finished GPU format. A shader layout/alignment decision could make the physical stride 32 bytes. At a
24-byte stride and eligible fraction f, geometry payload becomes `64 - 40f` bytes per original quad; at a
32-byte stride it becomes `64 - 32f`. Neither formula predicts fetch transactions or frame time.

Limit eligibility to exactly representable axis-aligned rectangles with constant corner attributes and matching
UV symmetry; retain the existing format for gradients, arbitrary models, liquids, special UVs and unsupported
overlays. Preserve the original diagonal and winding. Reconstruct integers before the same float conversions;
do not inflate geometry to conceal cracks. [Binary Greedy Meshing](https://github.com/cgerikj/binary-greedy-meshing)
demonstrates the general mask/compact-quad/vertex-pulling family, but its simpler voxel representation and
published timings do not establish Minecraft or Alkaline results. No code from it is needed for this proposal.

First measure eligible bytes, upload bytes and vertex-fetch cost with default and complex packs. Shader ALU,
extra format groups, gather/cache behavior and indirect-command complexity can outweigh storage savings.
Require exact old/new packed vertex reconstruction and original OpenGL capture parity.

**N04 — Use semantic occupancy masks to avoid scalar hidden-face preparation.**

The live [ChunkMesher.meshFace / faceKey](../modules/renderer/src/main/java/alkaline/renderer/world/ChunkMesher.java#L467)
visits six directions × 4,096 cells and resolves visibility before doing detailed appearance, AO and CTM work.
Build row masks for eligible cube faces and proven occluders while resolving cells. With x packed in a word,
an eligible positive-x candidate mask is `eligible & ~(opaque >>> 1)`; y/z use neighbouring row words. Enumerate
set bits and run existing appearance/lighting rules only on candidates. Preserve special models on their
existing path. Seed halo bits from the real padded snapshot.

For 16-cell rows, the inner directional scan has 1,536 row/direction masks instead of 24,576 cell/direction
positions. Classification, face enumeration, AO, CTM, merging and emission remain; **this is not a 16× mesher
speedup claim**. It may lose on sparse sections if setup dominates. The strongest workload is dense ordinary
terrain with many hidden faces.

“Non-air” is insufficient. Eligibility must encode the current cull-face rules, proven full coverage and leaf
policy; some opaque-looking special models cannot safely stand in for a full occluder. Keep ambiguous cases on
the scalar path. The probe below validates the reduced Boolean predicate, not those Minecraft classifiers.
After integration compare emitted payloads and visibility for slabs, stairs, glass, leaves, liquids, alternate
models, connected/emissive textures and the two-block lighting halo. Benchmark the live `ChunkMesher`, not just
the separate generic `SectionMesherBenchmark`.

**N05 — Propagate precise damage through separate dependency revisions.**

[Relighter.publish](../modules/game/src/main/java/alkaline/game/world/Relighter.java#L62) publishes changed light
sections. [ClientWorld.publishLight](../modules/game/src/main/java/alkaline/game/world/ClientWorld.java#L530)
marks the section and every neighbour, while
[GameView.beforeFrame](../apps/game-client/src/main/java/alkaline/clientapp/GameView.java#L640) sends the same
change stream to both terrain invalidation and chest discovery. A light-only publication can therefore cause
geometry preparation and a 4,096-cell chest scan without any block identity change.

Carry explicit topology/block-state, light, biome/appearance and block-entity revisions, plus changed sample
bounds or boundary masks. A light change confined to a section's interior cannot affect neighbours whose
two-block halo never reads it. Invalidate the intersecting dependencies; skip chest scans for light-only damage.
Use these revisions as cache keys for connectivity, resolved model choices and other reusable preparation.
This develops the first audit's narrower invalidation theme into a shared dependency contract.

For light-only changes, a later experiment can patch lighting attributes through recorded sample dependencies
instead of rebuilding positions/UVs. This is conditional: new light can break the uniform-light predicate that
allowed a greedy merge. Such a patch must detect that case and rebuild the affected geometry. Likewise AO,
neighbour-derived models and CTM are not independent of every block change. Do not promise universal relight-only
patches or move lighting into a differently interpolated shader volume without proving equivalence.

Measure cells changed → sections dirtied → sections built → bytes uploaded, separately for torches, explosions,
roof edits and packet lighting. Validate final state and strict captures across boundaries and rapid reversals.
The initial revision/boundary work is considerably less risky than the attribute-patching extension.

**N06 — Schedule background work by estimated cost and freshness deadlines.**

[SectionStreamer jobs](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/SectionStreamer.java#L215)
are ordered by horizontal distance. [World uploads](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/WorldRenderer.java#L756)
use a fixed 3 MiB frame budget; runtime entity assets have separate count budgets. Bytes and item counts do not
bound CPU preparation or driver allocation time. Distance also does not distinguish a newly broken nearby block
from a large initial-load mesh or background pack work.

After fixing obsolete-work cancellation (F04), collect conservative cost estimates by task kind and size.
Give nearby visible edits and input-related state a freshness deadline, then admit bounded optional work within
remaining CPU/transfer headroom. Split large tasks into resumable preparation stages where practical. Use age
to prevent starvation and bound stale-world time; maintain a full-throughput loading mode. Keep workers from
filling queues with more prepared memory than the uploader can consume.

This is an admission policy, not a reason to postpone ticks, hit processing or current input until spare time.
It should not add a frame queue or a blanket extra render thread. Alkaline already samples after GPU waiting;
preserve that. Measure p99/worst frames together with edit-to-visible latency, task age, queue bytes, input age
and time-to-ready. An algorithm that boosts FPS by indefinitely deferring visible updates fails. CPU core count,
memory bandwidth and discrete/UMA upload behavior need separate evaluation; FPSMaster's adaptive chunk budget
result cannot choose the policy.

**N07 — Make occlusion pay for itself, using current-frame conservative decisions.**

Alkaline already implements [two-phase terrain culling](decisions/0027-gpu-occlusion-culling.md); enabling it is
not a novel optimization. Its recorded Intel UHD 620 synthetic checks include both an occluded-view improvement
and an open-view regression. They do not qualify target GPUs. The
[current patch shader](../modules/renderer/src/main/resources/alkaline/renderer/vulkan/shaders/occlusion_patch.comp)
keeps fixed indirect records and patches instance counts, so command-processing overhead can remain even when
geometry is suppressed.

Estimate benefit in saved geometry/material cost, not hidden-section percentage alone: hiding many almost-empty
sections may pay less than hiding one complex section. Compare that benefit with box rasterization, pass split,
compute and barrier costs. Use asynchronous measurements, conservative hysteresis, minimum observation periods
and sparse diagnostic probes while bypassed. Start with an offline sweep to establish whether adaptation is
worth its complexity; do not copy FPSMaster's thresholds or switch on noisy single-frame timings.

A further Vulkan experiment is to test conservative entity/model bounds against current opaque terrain depth,
then compact only surviving GPU instance records into draws. Keep tags, shadows, held geometry and other passes
under their own visibility rules. No CPU readback is needed to save GPU work, but the CPU may still have posed
those entities; do not count that as saved. Old hidden results are hints only. A current-frame proof or a
conservative visible fallback is required on disocclusion, camera cuts and changing terrain.

Compare fixed records against stable compaction only at sufficiently large counts. If using
[indirect draw counts](https://docs.vulkan.org/refpages/latest/refpages/source/vkCmdDrawIndexedIndirectCount.html),
query and enable `drawIndirectCount`; its API's inclusion in a core version does not make the optional feature
automatic. Compaction and depth-test/compute transitions can cost more than the removed work. The
[Khronos barrier guidance](https://docs.vulkan.org/samples/latest/samples/performance/pipeline_barriers/README.html)
is relevant to that dependency cost, not a speedup forecast. Preserve order wherever blending requires it.

**N08 — Cache topology candidates independently of the exact camera orientation.**

[WorldRenderer.prepare](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/WorldRenderer.java#L1016)
reuses its walk only while exact camera coordinates, planes and grid version remain unchanged. The
[walk](../modules/renderer/src/main/java/alkaline/renderer/vulkan/world/WorldRenderer.java#L1089) combines
connectivity, outward movement and frustum pruning. At high FPS, a moving camera repeatedly performs graph work
whose topology did not change.

Compute a conservative topological candidate set keyed by camera section and topology revision, without exact
view-plane pruning. Filter it against the current frustum each frame, preferably through a spatial hierarchy
for larger sets. Keep geometry-install and shading-only changes from invalidating connectivity when its result
is unchanged. Preserve current-frame entity reachability semantics separately from cached candidates.

This can replace repeated graph traversal with cheaper bounds filtering between relevant changes. It can also
visit substantially more candidates than the current integrated walk, especially in large open worlds. Measure
that tradeoff before adopting it. An optional worker can prepare candidates only when the renderer can use a
complete conservative result or fall back synchronously. Never reuse a too-narrow list after the camera turns.
This is the safe avenue suggested by FPSMaster's reuse observations; the guarantees differ from its thresholds.

**N09 — Retain bounded UI layers instead of rerasterizing a mostly unchanged full scene.**

The [Compose host](../modules/renderer/src/main/kotlin/alkaline/renderer/vulkan/ui/ComposeLayerHost.kt#L525)
calls full-scene CPU rendering and copies the resulting pixels before changed-row detection. F05/F06 reduce
publication/upload traffic and avoid invalid updates. A further step is to keep unchanged widget/surface raster
layers resident, rerasterize the bounded layers whose displayed content or layout changed, and composite them
at full presentation rate. Hover/motion can sometimes update placement/opacity without regenerating the pixels.

Prototype a bounded HUD region first. Measure composition, raster, copy, upload and GPU composition independently.
ImageComposeScene is not assumed to expose a damage-rendering API: verify a supported Compose/Skia mechanism
before implementation, and include the cost of any extra scene/layer ownership. Respect z order, alpha encoding,
text anti-aliasing, clipping, shadows, glass bounds and animations crossing retained bounds. A full-scene fallback
is needed for changes that cannot be confined safely; layering cannot quietly alter the picture.

A GPU Skia/Vulkan backend is another possible experiment, but adopting it is not a free removal of the CPU
bottleneck: resource ownership, queue coordination and extra transitions must be designed and measured. More
small textures and draws can lose on some drivers. Keep Compose and the existing design language; this proposal
does not require new UI controls or a parallel hand-written HUD.

**N10 — Persist compiled asset products, and cache driver pipeline compilation separately.**

[BlockPalette](../modules/renderer/src/main/java/alkaline/renderer/world/BlockPalette.java) already compiles
models/rules into flat runtime data, and [TextureData](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/TextureData.java)
prepares immutable mip chains without Vulkan calls. Extend that separation with a bounded content-keyed cache
of decoded/mipped art, compiled palette/item products and icon raster results. Key it by ordered pack contents,
source version, compiler/format version and relevant options. Perform reads/validation/builds on workers; publish
only products from the current asset generation. Keep game code independent of cache files and tolerate misses.

Separately, [graphics pipeline creation](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanPipeline.java#L282)
passes a null pipeline cache; [compute creation](../modules/renderer/src/main/java/alkaline/renderer/vulkan/resource/VulkanComputePipeline.java#L59)
does likewise. Checked-in SPIR-V avoids source-shader compilation in play but does not eliminate driver pipeline
compilation. Pre-create known pipelines and investigate a persisted `VkPipelineCache`, keyed/validated for the
device and driver identity, with corrupt/incompatible data discarded. The
[Khronos pipeline-cache guide](https://docs.vulkan.org/guide/latest/pipeline_cache.html) describes this facility.
Do not require newer pipeline-binary/library extensions to address a core cache opportunity.

Measure cold and warm startup, dimension/resource changes and first encounters separately. Hashing, disk I/O,
cache growth and peak memory have costs; a warm cache does not prove higher in-game FPS. Preserve exact mipmap,
color, model and texture-animation results. This complements asynchronous preparation rather than replacing it.

**N11 — Carry known light contributions through the propagation queue.**

[Relighter.check](../modules/game/src/main/java/alkaline/game/world/Relighter.java#L72) recomputes
`raw` neighbourhood maxima while processing a queue; `raw` reads block properties, height and up to six
neighbours. Light data access repeatedly resolves sections. Increases can instead carry a known candidate
contribution and permitted propagation directions, reject dominated candidates early, and read block opacity
only when needed. Use batch-local section references and keep removal/repropagation explicitly separate.

[Starlight's technical explanation](https://github.com/PaperMC/Starlight/blob/fabric/TECHNICAL_DETAILS.md)
describes this general alternative and direction-aware propagation. Its modern lighting rules and code are not
an implementation template for Alkaline's 1.8.9 rules. No source is copied. Even the
[project README](https://github.com/PaperMC/Starlight) cautions that faster propagation in its measured client
cases need not materially change FPS.

This deserves priority only if light work remains material after batched mutations and precise invalidation.
Record light reads/writes, queue entries, dominated candidates and published section copies as well as tick/frame
time. Check all opacity/emission rules, competing sources, removals, skylight/height changes, unloaded boundaries,
rapid repeated changes and existing reach/queue limits against the intended legacy behavior. Merely moving the
current work to another thread is not the same algorithmic improvement and adds publication-order concerns.

**Independent probes run for this report**

Run `python3 docs/research/optimization-method-probes.py` from the repository root. The
[script](research/optimization-method-probes.py) uses only Python's standard library, fixed seeds, no external
project code and no generated files.

| Probe | Observed result | What it establishes |
| --- | --- | --- |
| Scalar versus row-mask face candidates, including halos and four semantic classes | 134 volumes; 309,831 candidate faces; identical candidate sets | Boolean prefilter feasibility for the stated simplified predicate |
| Candidate rectangular-record field packing | 16,384 field round trips; 186 bits fit 24 bytes | Field-capacity arithmetic and independent bit-packing round trips |
| Four ordinary armor masks | 336 versus 120 triangles | Source-derived geometry count, excluding other draws |

The mask probe does not validate real block-model classification, the packing probe does not decode/render a
quad, and the armor calculation does not measure GPU execution. None supplies an FPS estimate. They narrow
implementation questions without pretending that a synthetic mathematical model is target-hardware validation.

**What would establish first-class optimization**

Start by making one deterministic 1.8.9 gameplay workload replayable. Existing
[replay storage](../modules/game/src/main/java/alkaline/game/replay/ReplayReader.java) is a foundation, not a
complete benchmark player: camera/input, RNG, ticks, resource generations and measurement windows also need
control. Use wall-clock windows so faster variants render more frames of the same interval; verify workload
signatures such as visible instances, geometry, updates and animation phase. Run real uninstrumented play too.

Qualify implementations across the following axes, without averaging away a failing case:

| Axis | Required distinctions |
| --- | --- |
| Hardware | GTX 10 Series and older, inclusive, on actual Vulkan 1.3-capable GPU/driver combinations today; record exact model, driver, VRAM and selected memory heaps. Include more than one architecture where available. Newer GPUs are supplemental development evidence. AMD/Intel tests describe those exact devices and do not assert unqualified equivalence. |
| Platform | Windows and Linux separately, with presentation mode/compositor recorded |
| Bottleneck | CPU-limited scenes, geometry-heavy scenes, high-resolution fragment/UI pressure, upload/allocation bursts, low-memory pressure |
| Scene | Sparse PvP, crowded equipped players, named decorations/chests, enclosed and open terrain, moving camera, block/light churn, animated/mixed-resolution packs, map updates |
| State | Cold start/first encounter, warm steady state, reload/dimension change, sustained memory use |
| Output | Same resolution, distance, assets, scene content, UI and animation semantics; deterministic RGBA parity |

Measure p50/p95/p99 and long-frame counts, input age and presentation behavior, CPU/GPU durations, allocation,
retained heap/VRAM, upload bytes, stalls and update-to-visible latency. Record CPU/JDK, OS, GPU/driver, resolution,
scene, settings and sample duration. Use counterbalanced A/B with independent launches and duplicate-baseline
controls. Report uncertainty against each scenario's own variability. Never discard GC, streaming or allocation
hitches caused by the implementation; externally disturbed windows must be labelled and retained in records.

Keep diagnostic counters cheap and compare profiling enabled/disabled. Use optional pipeline statistics only
when supported and enabled; query overhead itself can perturb timings. A deletion/resolution probe can estimate
the ceiling on a class of work, but it changes the workload, so it is diagnostic evidence only. Confirm any
candidate with the complete unchanged scene. A faster CPU subsection can still be worthwhile for lower load or
headroom, but it does not establish a frame-time or latency win.

For graphics changes, the required gate remains
[apps:screen-space-check](../apps/screen-space-check/README.md) on matching deterministic original OpenGL and
Vulkan PNG captures: every decoded RGBA difference fails. Do not copy FPSMaster's tolerances, omit alpha, align
images or ignore regions. Old/new Vulkan comparisons are useful additional checks. There were no supplied
matching captures for this report, and none of these rendering proposals has passed that gate.

A justified future claim would be specific: Alkaline meets or improves frame-time/latency/memory results for
the stated 1.8.9 workloads and GPU/driver/OS combinations while preserving output. A universal “fastest client”
claim requires much broader comparative evidence. Today, the accurate description is **a promising architecture
with strong optimized components and substantial remaining headroom**.
