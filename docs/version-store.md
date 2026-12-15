# The version store

Alkaline keeps everything that changes between Minecraft releases as data ([decision 0029](decisions/0029-multi-version-1-8-9-and-26-3.md)).
All supported releases live in one file, `modules/version/src/main/resources/alkaline/version/versions.akvs`,
which ships inside the `modules:version` jar. `alkaline.version.VersionData.load(id)` reads one release from it.
`tools/version-extract` writes it. Nothing else writes the file, and it is never edited by hand.

## Container (format 1)

The file is a pool of distinct values. Each value is written once, after the values it contains, and other
values refer to it by its index in the pool.

| Part | Encoding |
| --- | --- |
| Header | the bytes `AKVS`, then the format byte `1` |
| Value count | varint |
| Values | in pool order, each as a tag byte and a payload |
| Root | varint reference to the root value |

The tag byte selects one of these value kinds:

| Tag | Kind | Payload |
| --- | --- | --- |
| 0 | null | none |
| 1 | false | none |
| 2 | true | none |
| 3 | integer | zigzag varint (64-bit) |
| 4 | double | 8 bytes, big-endian IEEE 754 |
| 5 | string | varint byte length, then the UTF-8 bytes |
| 6 | list | varint count, then the element references |
| 7 | map | varint count, then pairs of (key reference, value reference); keys are strings, and order is preserved |

Rules:

- Every reference points to an earlier value. A reader decodes the file in one pass and rejects a reference that
  points forward.
- Integers and doubles are distinct, so `1` and `1.0` are two values.
- Identical content is stored once, wherever it occurs, so a release is a delta over shared content without any
  patch chain. Every release still decodes on its own.
- A reader shares identical values as the same object.
- A change to this encoding raises the format byte. A reader rejects any format it does not know.

## Schema

The root value is `{"versions": {"<id>": <version tree>, ...}}`. Releases are ordered legacy first, then by data
version (which rises with every release and snapshot), then by protocol number, then by id. The order depends only
on the releases, so a release inserted later (an older one, or a snapshot between two releases) produces the same
file as if it had been there from the start, and it costs only what differs from content already stored. A version
tree has these keys:

| Key | Meaning |
| --- | --- |
| `id`, `protocol`, `family` | release id, protocol number, and family (`legacy` or `modern`) |
| `assetIndex` | asset index id the client jar names |
| `dataVersion`, `resourcePack` | world data version and resource pack format (modern) |
| `downloads` | official Mojang `client` jar and `assetIndex` JSON descriptors (`{"url", "sha1", "size"}`) |
| `sections` | `{"min", "max"}`: the overworld section range, read from the server's own `dimension_type/overworld.json` |
| `blocks` | the block table (below) |
| `packets` | `{state: {clientbound / serverbound: [names in id order]}}` (modern) |
| `registries` | `{registry: [names in network id order]}` for built-in registries (modern) |
| `items` | `{"defaultSwing", "entries": {item: facts}}`: item default components that combat and item use read, with every value explicit (modern; below) |
| `entities` | `{type: facts}`: every entity type's size, tracking, interpolation and hit facts (modern; below) |

Names omit the `minecraft:` prefix. Unknown keys fail to load, so a typo fails loudly.

### Blocks

`blocks` is `{"count", "states"?, "stateFlags"?, "blocks": [entry, ...]}`.

**Legacy entries** carry their sparse `id` and per-block columns:

- `material`, `render`, `layer`, `tint`, `sides`;
- `light`, `opacity`, `offset`;
- `flags`, a list of names.

**Modern entries** carry no id and no state range. The id is the entry's position. The block's states follow
the previous block's, one state per combination of `properties`, with the last property varying fastest. Each
property is `[name, value, ...]`, and properties are sorted by name. `default` is the default state's offset
within the block's range, written only when it is not 0. Leaving ids and ranges out keeps an unchanged block's
entry identical across releases, so the store shares it.

**Per-state columns** of modern entries hold one value for all of the block's states, or
`{"each": [one value per state]}`:

| Column | Value |
| --- | --- |
| `light` | light emitted, 0..15 |
| `dampening` | light absorbed, 0..15 |
| `stateFlags` | bitmask; bit *n* is `blocks.stateFlags[n]` |
| `collision`, `outline`, `occlusion` | a shape: `[[minX, minY, minZ, maxX, maxY, maxZ], ...]`, without the block's random offset |
| `renderShape` | `model` or `invisible` |
| `destroyTime` | hardness; -1 means unbreakable |
| `soundType` | through 26.3: `{"break", "step", "place", "hit", "fall", "volume", "pitch"}` |
| `soundSet` | from 26.4: a `block_sound_set` registry entry, or `none` (vanilla defaults are stored in `blocks.soundSets`) |
| `fluid`, `fluidAmount` | the fluid name and its amount, 0..8 |

**Per-block columns** of modern entries:

- `friction`, `speedFactor`, `jumpFactor`, `explosionResistance`;
- `bounceRestitution`, written only when it is not 0 (from 26.3);
- `dynamicShape`;
- `offsetFunction`: `{"type": "xz" | "xyz", "maxHorizontal", "maxVertical"}`.

These facts come from Alkaline's block probe. The probe runs against the release's own server jar at
extraction time, so none of these values is maintained by hand.

Render layers are not stored. From 26.x on, Minecraft derives a block's layer from its textures'
transparency (`ChunkSectionLayer.byTransparency`), and Alkaline does the same from the atlas when it loads.

### Items

`items.entries` maps an item name to the facts the release probe found for it; an item with none is absent.
`items.defaultSwing` (`{"type", "duration"}`) is the swing of every item without its own. Every value inside a
fact is explicit, so a reader never needs a codec default.

| Key | Meaning |
| --- | --- |
| `attributes` | `[{"attribute", "amount", "operation", "slot"}]`: the item's attribute modifiers (attack damage and speed, reach) |
| `useAnimation`, `useDuration` | what vanilla's own item answers for use (eat, drink, block, bow, spear, ...) and its ticks; -1 when the user decides it (a crossbow) |
| `useEffects` | `{"canSprint", "speedMultiplier"}` while in use, written for every usable item |
| `weapon` | `{"itemDamagePerAttack", "disableBlockingSeconds"}` |
| `blocksAttacks` | `{"blockDelaySeconds", "disableCooldownScale"}` (shields) |
| `piercingWeapon` | `{"dealsKnockback", "dismounts"}` (the spear's jab) |
| `kineticWeapon` | `{"contactCooldownTicks", "delayTicks", "forwardMovement", "damageMultiplier"}` and optional `dismount`, `knockback` and `damage` conditions `{"maxDurationTicks", "minSpeed", "minRelativeSpeed"}` (the spear's charge) |
| `attackRange` | `{"minReach", "maxReach", "minCreativeReach", "maxCreativeReach", "hitboxMargin", "mobFactor"}` |
| `attackAnimation`, `interactAnimation` | `{"type", "duration"}`: `none`, `whack` or `stab` |
| `minimumAttackCharge` | the attack strength below which the item cannot attack |
| `useCooldown` | `{"seconds"}` and an optional `group` |
| `glider`, `equipSlot` | the item glides when worn; the slot it equips to |

### Entities

`entities` maps each entity type name to `{"width", "height", "eyeHeight", "category", "updateInterval",
"trackingRange", "living", "interpolation", "hurtClient", "pickable", "attackable"}`, plus `"fixed": true` for a
type whose size does not scale. `interpolation` is `none`, `linear` (three ticks) or `stepped` (over the update
interval). `hurtClient` says the client simulates a hit on the type (vehicles, hanging entities). `pickable` and
`attackable` are vanilla's answers for the type, or `"dynamic"` where they depend on the entity's state.

## Text form

`dump <id>` writes a release as JSON for review:

- Each block entry sits on one line.
- Long name lists put one name per line.
- Shapes move to a `blocks.shapes` table, and columns refer to them as `"@n"`.

`add-source <file>` reads that form back. Dump, add-source and a second dump give byte-identical text. The 1.8.9
tree, exported once from the Java tables, is kept in this form at `tools/version-extract/sources/1.8.9.json`.
Phase 1's gate (`LegacyVersionDataTest`) checks the stored copy against `Blocks189`, entry by entry.

## Adding a release

Commands run from the repository root:

```bash
./gradlew -p tools/version-extract run --args="add 26.4"           # fetch, data generator, probe, store
./gradlew -p tools/version-extract run --args="diff 26.3 26.4"     # what the port has to cover
./gradlew -p tools/version-extract run --args="dump 26.4 /tmp/26.4.json"
```

Where `diff` shows a new packet, a new property or a changed fluid, the codec or renderer needs work. Renumbered
ids and changed facts are data only. When a release changes an API the probe calls, as 26.4 did by replacing
`SoundType` with the `block_sound_set` registry, `add` stops with a compile error naming the call. The probe
then gains a branch for the new API, and older releases keep working through the old branch.

The extractor runs a child JVM with about 900 MB of heap. On the 3.6 GiB development laptop, stop the Gradle
daemons first.
