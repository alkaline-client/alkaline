# Alkaline code review

Nov 4, 2026 · @Salmon Salmon

## Summary

The codebase is unusually careful for a hobby client, but it has two crash bugs, one network hang and a handful of security gaps worth fixing before the next release.

- **Reviewed:** `alkaline-client/alkaline`, main at `0b2117f` (version 2026.1.2-dev): about 96,300 lines in 372 Java/Kotlin source files and 100 test files. I read the hot paths in full (chunk mesher, world renderer, translucency sorter, geometry pool, network connection, session decoder, client world, account sign-in, local server, plugin host, server packs, yt-dlp, click fix) and sampled the rest with targeted searches.
- **Static review only.** The build needs a Java 25 compiler and Maven Central, and neither was reachable from this workspace, so nothing was compiled or run. Each finding below was traced in the source; none was reproduced.
- **Severity:** High = a crash or hang a user or server can trigger; Medium = wrong behavior or a real security gap; Low = robustness, hygiene or a nit.

## Bugs and robustness

Two findings can take the client down from outside: a resource pack with uneven texture sizes, and a malformed compressed packet.

| # | Severity | Where | Problem | Fix |
| --- | --- | --- | --- | --- |
| B1 | High | `WorldRenderer.upscale`, WorldRenderer.java:480 | Every block layer is scaled up to the largest texture width by `size / width`, assuming it divides evenly. A 48 px pack that leaves vanilla's 32 px `water_flow` alone gives factor 1, and the copy reads past the source: `ArrayIndexOutOfBoundsException` while loading textures. 24 px textures fail the same way. | Resample with a non-integer nearest-neighbor step, or keep one texture array per size. |
| B2 | High | `Connection.read`, Connection.java:146 | The inflate loop only breaks on `finished()` or `needsInput()`. A compressed packet whose zlib header asks for a preset dictionary returns 0 forever with `needsDictionary()` true, so the network thread spins at 100% until the player leaves. | Throw when `inflate` returns 0, including `needsDictionary()`. |
| B3 | Medium | `ServerSession.connect`, ServerSession.java:366 | After login the read timeout is set to 0. A half-open connection (router drop, server freeze) never times out; vanilla disconnects after 30 s of silence. | Keep a 30 s read timeout during play. |
| B4 | Medium | `AccountManager`, AccountManager.java:129–208 | Signing out while the saved session is being restored does not stop the restore worker. When it finishes, `complete()` writes the refresh token back to disk and shows the player signed in. | Bump a generation counter in `signOut()` and have `complete()` drop stale results. |
| B5 | Low | `Connection.close`, Connection.java:167 | `close()` ends the `Inflater` and `Deflater` while another thread may be using them. A send that races a disconnect throws `NullPointerException`, and `ServerSession.send` catches only `IOException`, so it reaches the game thread. | End them under `sendLock` after the reader stops; catch `RuntimeException` in `send`. |
| B6 | Low | `ClientWorld.precipitationHeight`, ClientWorld.java:257 | The render thread computes the cache from old sections, the network thread clears it, then the render thread stores the stale array. Rain and snow stay wrong in that column until the next change. | Stamp the cache with a per-column version and store only if it is unchanged. |
| B7 | Low | `ClientWorld.setBlocks`, ClientWorld.java:415 | The class promises immutable section snapshots, but `setBlocks` writes into a section's array after constructing it, and readers load `column.sections[i]` without synchronization. Safe on x86 in practice, not under the Java memory model. | Fill the arrays first and build the `Section` at publish time. |
| B8 | Low | `GeometryPool`, GeometryPool.java:19 | Freed geometry is recycled after three `beginFrame()` calls, not after the GPU finishes. If uploads are prepared on frames that are never submitted (minimized window, failed acquire), memory can be reused while still in flight. | Release against frame fences or a timeline semaphore value. |
| B9 | Low | `TranslucentSorter`, TranslucentSorter.java:9 | Called exact, but quads inside one cell keep emission order, which is right only for convex blocks. Stained-glass panes are translucent and cross-shaped, so their arms can blend in the wrong order from oblique views. | Check panes against OpenGL captures; order quads within a cell by center distance if needed. |
| B10 | Low | `ServerSession`, ServerSession.java:337, 343 | The event queue is unbounded, so a stalled game thread lets a server grow it without limit. `entityId` is written on the network thread and read on the game thread without `volatile`. | Cap the queue (disconnect past a limit); make `entityId` volatile. |

## Security and privacy

The network-facing code is well bounded; the gaps are in what the client hands to other processes and to Windows' shell.

| # | Severity | Where | Problem | Fix |
| --- | --- | --- | --- | --- |
| S1 | Medium | `WorldRenderer.loadTextures`, WorldRenderer.java:318; `ImageDecoder.MAX_DIMENSION` | Every block layer takes the size of the largest texture. A server pack with one 4096 px texture makes each of several hundred layers 64 MiB: tens of GiB, far beyond the 2–11 GB on the supported GTX 10-series and older cards. Any server can crash its players this way. | Cap the layer size (512 px, say) and downscale outliers, or keep one array per size. |
| S2 | Medium | `AccountManager.TOKEN_VARIABLE`; every `ProcessBuilder` | The launcher's Minecraft access token stays in `ALKALINE_ACCESS_TOKEN`, and every child process inherits it: the local Paper server, yt-dlp (which loads its own plugins) and the relaunch. | Remove the variable from `pb.environment()` for children that do not need it. |
| S3 | Medium | `IntegratedServer.link`, IntegratedServer.java:519 | On Windows the world folder's name goes through `cmd /c mklink /J`. cmd parses `&`, `\|` and `^` in arguments Java leaves unquoted (no space in the path), and expands `%VAR%` even inside quotes. A downloaded map whose folder name contains `&` can run a command, and `%` breaks the link. | Avoid cmd (a container layout that needs no junction), or reject or escape those characters. |
| S4 | Low | `LibinputClickFix.apply`, LibinputClickFix.java:64 | Root runs a script from a user-owned temp file. Any process of the same user can rewrite it while the polkit dialog is open, and gets root once the player types the password. | Pipe the script to `pkexec /bin/sh -s` on stdin, or ship a root-owned helper. |
| S5 | Low | `OAuthClient`, MicrosoftAuth.java:106 | The sign-in sends a `state` nonce but no PKCE challenge, and it runs as another project's public client ID (already noted in decision 0003), which Microsoft can revoke. | Register Alkaline's own Azure app and add PKCE (S256). |
| S6 | Low | `ServerSession.handle`, ServerSession.java:646 | The client announces itself as brand `vanilla`. Some servers' rules forbid misreporting the client. | Send `alkaline`. |
| S7 | Low | `IntegratedServer.writeEula`, IntegratedServer.java:357 | Mojang's EULA is accepted on the player's behalf without showing it. | Show a one-time notice with the EULA link before the first singleplayer start. |

## Efficiency

The hot paths are already lean; the biggest remaining wins are texture memory and how much the greedy mesher can actually merge. None of this can be claimed without the benchmark harness the README still lists as a milestone.

| # | Impact | Where | Observation | Suggestion |
| --- | --- | --- | --- | --- |
| E1 | High | `WorldRenderer.loadTextures`, WorldRenderer.java:318 | One shared layer size means a 16 px pack with a single 128 px texture stores every layer at 128 px: 64× the memory per layer, plus mips. Mixed packs are common because packs are layered over vanilla. | One texture array per size class, with the frame table pointing into the right one. Also fixes B1 and S1. |
| E2 | High | `ChunkMesher.faceKey` / `mergePlane`, ChunkMesher.java:490, 817 | Faces merge only when all four corners have the same light and occlusion, so smoothly lit terrain merges little. Biome tints in the appearance key will split merges further once biome colors land. | Measure the merge ratio first. If it is low, move light and AO out of the vertex into a per-section light texture sampled in the shader; geometry then merges regardless of lighting. |
| E3 | Medium | `WorldRenderer.writeDrawData`, WorldRenderer.java:1094; `renderSolid`, 1284 | If the 8 MiB stream region cannot fit the origins or draw records, `prepared` is false and no terrain is drawn that frame: a one-frame flash of an empty world. | Reserve the world's draw data first, or redraw the previous frame's records. |
| E4 | Low | `EntityView.submitChild`, EntityView.java:1580 | Each baby mob allocates an `int[]`, two `boolean[]` and a matrix clone every frame, against AGENTS.md's allocation rule. | Static part tables and reusable scratch arrays. |
| E5 | Low | `ChunkMesher.computeBrightness`, ChunkMesher.java:292 | `new int[]{SY, SX, -SX, SZ, -SZ}` is allocated inside the per-cell loop (escape analysis may remove it, but nothing guarantees it). | A `static final` array. |
| E6 | Low | `Connection.send`, Connection.java:87 | Each packet is copied three times through new arrays before it is written. | Write the id and body straight into one reusable buffer. |
| E7 | Low | `WorldRenderer.writeSolidPass`, WorldRenderer.java:1133 | All visible sections are scanned once per geometry page. | Bucket sections by page during the visibility walk. |
| E8 | Low | `ClientApp` main loop, ClientApp.java:631 | Ticks run on the render thread, up to 10 per frame after a stall, so a hitch is followed by another long frame. | Spread catch-up ticks over a few frames. |

## Coding style and hygiene

Naming and comments are consistently good; the problems are provenance, one stale claim, and missing tooling.

1. **Decompiled code in the tree.** 21 source files contain MCP identifiers (`func_152455_a`, `p_152456_0_`, `field_…`) and vanilla's own message strings. The NBT package and the noise generators are close to verbatim, in a different brace style from the rest. The port map allows ports, but AGENTS.md says to borrow as little as possible and to check license and provenance. Shipping decompiled Mojang code is a legal risk for a distributed client. Rewrite these from the documented formats and algorithms, with the existing round-trip tests as the check.
2. **A README claim the code does not back.** The README lists an "asynchronous 20 Hz snapshot tick loop" in `modules/client`. `GameLoop` exists, but only its test uses it; the game ticks on the render thread in `ClientApp`. Wire it in or delete it and correct the README, as AGENTS.md asks docs to stay honest.
3. **No logging layer.** Main code has 177 `System.out`/`System.err` prints and 10 `printStackTrace` calls. There are no levels and no log file, so player bug reports arrive without context. `System.Logger` (JDK, no new dependency) with a file handler would cover it.
4. **No formatter, analyzer or CI.** Java compiles with `-Xlint:all -Werror`, but no Spotless, Checkstyle, ktlint, detekt or Error Prone is configured, and the repository has no CI workflow. A formatter would also settle the mixed brace styles from item 1.
5. **Very large classes.** `EntityView` (2,605 lines), `ClientApp` (2,214), `ChunkMesher` (1,975), `VulkanRenderer` (1,938), `WorldRenderer` (1,510) and `PlaySession` (1,501). `EntityView` and `ClientApp` mix many responsibilities and would split cleanly (per entity family; menu, session and frame loop).
6. **Inline fully qualified names.** 89 places in Java write `java.util.…` inline instead of importing it, for example in `ClientWorld` and `EntityView`.
7. **Tests miss the edge cases above.** 100 test files (12,800 lines) cover pure logic well. Nothing exercises a preset-dictionary packet (B2) or mixed texture sizes (B1); both deserve regression tests.

## Already done well

- **Untrusted input is bounded almost everywhere:** packet frames (2 MiB), uncompressed size (8 MiB), every array count in the session decoder, NBT depth (512) and size (2 MiB), JSON depth (32), image size (4096 px, 32 MiB), status pings (1 MiB) and server packs (50 MiB).
- **Server packs are safer than vanilla's:** only http and https, hashes checked against a strict pattern before they name a file, so the old `level://` and path-traversal tricks do not apply.
- **Downloads and processes:** the Paper jar is pinned by SHA-256, the local server binds to 127.0.0.1, yt-dlp gets `--` before every URL, and no command is built through a shell except the Windows junction (S3).
- **Renderer design:** a copy-on-write world with a collision-resistant column key, bit-packed 16-byte vertices, a visibility walk over the mesher's flood-fill graph, budgeted uploads and re-sorts, deferred frees, and GPU resources released on partial failure.
- **Vanilla parity is deliberate:** the code mirrors 1.8.9's rounding and order of operations (model weights, AO brightness, explosion offsets) and says so in comments.

## Suggested order

Fix what outsiders can trigger first, then the texture rework that clears three findings at once.

- [x] B2: fail the inflate loop on a zero-byte step (a few lines, plus a test)
- [x] B3: keep a 30 s read timeout during play
- [x] B1, S1: layer size is a common multiple of the art sizes, capped at 512 px and 256 MiB per array (`LayerSizing`), with tests. E1 is bounded by the same cap but still shares one size per array; per-size arrays need descriptor arrays in the terrain, damage overlay and particle pipelines.
- [x] S2: the token is stripped for the local server, yt-dlp and pkexec. Still inherited by the browser that `SDL_OpenURL` starts (fix on the launcher side: hand the token over another way).
- [x] S3: the junction paths reach cmd only as quoted variables (`/d /v:off`); not yet run on Windows
- [x] B4: generation check in `AccountManager.complete()`, with a test
- [x] Style item 1 (2026-11-06): the NBT package (`Nbt`, `NbtCompound`, `NbtList`, `NbtIo`) and the noise generators (`ImprovedNoise`, `SimplexNoise` and their octaves) are rewritten from the format and the algorithms. Noise stays bit-identical to 1.8.9 against the recorded reference values, and NBT reading charges less than vanilla's accounting so nothing vanilla accepts is refused. No MCP identifiers remain in source.
- [ ] Build the benchmark harness, then measure E2 before changing the mesher
- [x] B5–B8, B10, S4, S6, S7, E3–E8, style items 2 and 7 (2026-11-06)
- [ ] B9: needs OpenGL captures of panes first; S5: needs Alkaline's own Azure app registration, which the maintainer cannot create (Azure is unavailable in their region), so it waits on a community-provided client ID (no source confirms PKCE on the `login.live.com` endpoints either); style items 3–6
