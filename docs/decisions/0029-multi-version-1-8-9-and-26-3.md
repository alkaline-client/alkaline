# Architecture decision 0029: Multi-version: 1.8.9 and 26.3+

Status: accepted 2026-11-10. Implementation starts with this charter; see [Phases](#phases). Supersedes the
1.8.9-only rule of [decision 0001](0001-runtime-and-ui.md), `AGENTS.md` and `README.md`, and the porting ban in
[the world renderer roadmap](../roadmap-vulkan-world-renderer.md).

## Context

Alkaline plays 1.8.9 natively: it speaks protocol 47 itself and reads the Mojang jar only as an asset archive. Its
1.8.9 behaviour was ported from MCP ([port map](../reference-port-map.md)). Not every player is on 1.8.9, so
Alkaline should play current servers just as natively, through the same Vulkan renderer, UI, input and settings.

Facts that shape the design (checked 2026-11-10 against Mojang's version manifest and the 26.3 jars):

- **26.3:** released 2026-09-15, protocol 777, data version 5023, Java 25, asset index `34`. Its own stack is
  LWJGL 3.4.3 with SDL, Vulkan, VMA and shaderc, and a Vulkan 1.3 minimum, the same as Alkaline's. The jar is not
  obfuscated.
- **Protocol size:** 26.3's packet report lists 144 clientbound and 69 serverbound play packets, plus 21 and 10
  in the configuration phase; 1.8.9 has 74 and 26 play packets. Churn between releases is small: 1.21.11 to 26.1
  added 2 clientbound and 3 serverbound play packets.
- **Block states:** 26.3 has 1,286 blocks and 35,723 states (highest id 35,722). They fit the renderer's 16-bit
  `char` cells and `BlockPalette.STATES = 1 << 16`. Vanilla numbers each block's states with its properties
  sorted by name, the last varying fastest; the generator checks every state id against that rule.
- **Vertical range:** `WorldRenderer` and `SectionStreamer` already take a section range. Only
  `ClientWorld.SECTIONS = 16` and `GameView` hard-code sections 0 to 15.
- **Data Mojang publishes:** the server jar's data generator (`net.minecraft.data.Main --reports`) writes block,
  registry, packet, command and registry-component reports. The client jar carries blockstate, model, item
  definition and equipment JSON.
- **Data Mojang does not publish:** entity and block-entity geometry exists only as code (282 model classes, 324
  entity renderers and 71 block-entity renderers in 26.3).
- **Seams:** `modules/game`, `modules/renderer` and `modules/ui` do not import each other. `apps/game-client` is
  the only bridge.

## Decision

1. **Alkaline supports Minecraft 1.8.9 and every release from 26.3 on, natively.** Alkaline speaks each protocol
   itself. It does not host or patch Mojang's client.
2. **Two protocol families.** `LEGACY` is protocol 47. `MODERN` is protocol 777 and later. Families differ in
   code: the wire format, the configuration phase, and 1.8's metadata-plus-neighbour block model. Both emit the
   same client events.
3. **Releases inside a family differ in data, not code.** Every supported release lives in one Alkaline-owned
   binary file, the version store ([format](../version-store.md)), shipped inside `modules/version`'s jar. Each
   release is a version tree: identity, block states and their probed facts (light, shapes, physics, sounds,
   fluids), packet ids and registries; items, entities, entity geometry and moved asset paths join it as the phases
   need them. The store keeps every distinct value once, so a release is a delta over shared content: in the
   26.4-snapshot-8 preview, 1.8.9 and 26.3 take 251 KB and the snapshot adds 104 KB. The dependency-free loader
   in `modules/version` (`alkaline.version`) resolves a release once per session into primitive arrays; hot
   paths never read maps. It is its own module, not part of `modules/game`, so the game and renderer modules can
   both read it without depending on each other. Small codec changes between releases are variants keyed by
   protocol number.
4. **Extracted by a standalone tool.** `tools/version-extract` has its own Gradle build and is never part of the
   client. It downloads a release's jars (SHA-1 checked against Mojang's manifest) into the ignored
   `.version-cache/`, runs the server's data generator for blocks, packets and registries, and runs Alkaline's
   block probe against the release's server jar for per-state facts the reports lack. The probe is compiled and
   run in a child process at extraction time. It then writes the release into the store. Hand-maintained inputs
   (the 1.8.9 tree exported from the Java tables, per-release overlays) are text under
   `tools/version-extract/sources/`. `diff` between two releases scopes each new release's port, and `dump`
   gives any release's text form for review.
5. **No generic Minecraft abstraction.** Code depends on the version bundle and the family's events, not on an
   adapter interface per release. A new release is a data bundle, codec deltas and an entry in `GameVersions`.

## Porting policy

Alkaline ports 26.x behaviour and geometry from Mojang's code the way it ported 1.8.9 from MCP. The owner made this
decision knowing the consequence below.

- **The reference:** a local decompile of the unobfuscated 26.x jars in the ignored `reference/<id>/` directory.
  It is read-only and is never compiled into or shipped with Alkaline.
- **What is committed:** Alkaline's implementation, including code written with Mojang's code as reference, its
  data tables (entity cuboids, shapes, flags, codec layouts), and Minecraft assets wherever Alkaline needs them.
  The owner directed this on 2026-11-11: Alkaline's initial shape already depends on both. Whole Mojang jars and
  the raw decompiled `reference/` tree are not committed; the client still reads the bulk of its assets from the
  player's own jar.
- **Provenance:** a port names the reference class it follows in its commit, and in a short source comment where
  a reader would otherwise not know the origin. Data overlays name their source class; committed assets name the
  release they come from.
- **Consequence:** Alkaline's repository is public. Ported code and geometry are work derived from Mojang's code,
  as MCP-based clients are, and committed assets are Mojang's own files, which Minecraft's EULA does not license
  for redistribution. This is an accepted, recorded risk, not a hidden one.

## What changes for existing rules

- `AGENTS.md`, `README.md` and decision 0001 no longer limit this repository to 1.8.9. The rule against
  speculative multiversion infrastructure becomes a rule against infrastructure for versions Alkaline does not
  ship.
- The roadmap's ban on porting from 26.3 is lifted for the scope above.
- 1.8.9 parity decisions (0012 to 0014, 0016 to 0019 and 0028) apply to the legacy family. Modern equivalents are
  ported from 26.x, not carried over from 1.8.9.
- Decisions 0003 (server pings), 0006 (state ids), 0011 (protocol coverage), 0022 (plugin manifest), 0024
  (singleplayer server) and 0025 (launcher version) carry notes that point here.
- The Gradle root project is `alkaline`. User data moves from `~/.alkaline/legacy` to `~/.alkaline` through an
  explicit, one-time settings migration (phase 2).

## Phases

1.8.9 keeps working unchanged through phases 0 to 2.

0. **Charter.** This decision and the amended documents.
1. **Version data.** The version store, its loader, `tools/version-extract`, 26.3 in the store, and an export of
   the 1.8.9 tables (`Blocks189`, `BlockStates189`, biomes, entity types, metadata, mob models). Gate: the exported
   1.8.9 data equals the existing Java tables, entry by entry, before those tables are deleted.
2. **Neutral core, 1.8.9 only.** `ClientWorld` section range and state ids, `BlockPalette` from data, per-state
   mesher flags, version-neutral events, `modules:protocol-legacy`, scene-based entity rendering, plugin ABI v2,
   the `~/.alkaline` migration. Gate: all tests pass, renderer captures are identical under
   `apps:screen-space-check`, and the mesher benchmark shows no p95 regression.
3. **Modern join.** `modules:protocol-modern`: status, login, configuration, chunk batches, paletted sections and
   light, position sync. Checked against a local vanilla 26.3 server in offline mode. Started 2026-11-11: login,
   configuration and the play session's join-and-stand packets exist and pass a scripted end-to-end test. On
   2026-11-11 `apps/diagnostics --connect-modern` joined a local vanilla 26.3 server (offline mode, flat world,
   view distance 3): 81 chunks decoded, the column under the player read bedrock, dirt, dirt,
   `grass_block[snowy=false]` with sky light 15 above, and the player stood for 7 s without a server warning.
   Entities, inventory, chat signing, movement physics and rendering are still to come.
4. **Modern world rendering.** 26.3 atlases, multipart blockstates, tints, fluids, sky and fog from the dimension
   type, core block entities.
5. **PvP slice, the first 26.3 milestone.** Players, common mobs, projectiles and equipment; ported 26.3 movement
   with anticheat-safe packets; attack cooldown, shields, sweeps, criticals and the mace; data components, the
   offhand and containers; signed chat; the modern HUD. Checked against Grim on 26.3. Started 2026-11-21:
   `modules:protocol-modern` decodes the HUD-state packets (tab list, scoreboard objectives, scores, display
   slots and teams, titles, action bar, tab header and footer, boss bars, experience, item cooldowns) and keeps
   them in `ModernPlayerList`, `ModernScoreboard`, `ModernBossBars` and `ModernCooldowns`, ported from 26.3's
   `ClientPacketListener`, `Hud`, `PlayerTabOverlay`, `BossHealthOverlay` and `ItemCooldowns`. `ModernEffects`
   decodes sounds (positioned, entity, stop), particles with every 26.3 option type, level events and block
   events into events named by the store's registries. `ModernWorld` keeps the block entities chunks list,
   applies `block_entity_data` updates of the same type, and drops a block entity when its block changes, as
   26.3's `LevelChunk` does. `ModernBlockEntities` reads sign, banner and skull update tags. On 2026-11-22 the client
   gained a preview join: a status ping picks the family, and a server speaking a modern release from the store
   joins through `ModernSession` with the ported movement on the 20 Hz tick, chat and commands, and the HUD
   (vitals, experience, titles, action bar, tab list, sidebar, boss bars) over the menu background. No world,
   entity, item, sound or particle is drawn or played, and the server list tags such servers "HUD preview".
   26.3 is not playable.
6. **Later.** Singleplayer on a vanilla 26.3 server child process, the remaining content, modern replays, and 26.4
   as the first run of the per-release workflow.

## Risks

- **Licensing:** see [Porting policy](#porting-policy).
- **Breaking changes:** plugin ABI v2 breaks existing plugins (manifests list supported versions instead of
  `minecraft: "1.8.9"`), and the user data move needs a migration.
- **Long tail:** entity models and animations are the largest open-ended cost. Phase 5 limits them to what PvP
  needs.
- **Verification on the development laptop:** 3.6 GiB of memory runs a 26.3 server only with a small heap and a
  short view distance. It does not qualify Windows or target-class GPUs.
