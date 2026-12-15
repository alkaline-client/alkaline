# Feature ideas: QoL, small bits, and what players complain about

Research notes, 2026-11-06. A backlog to pick from, not a plan. Alkaline's simplicity rule still applies: an
idea earns a place only if it replaces something or answers a real need, and options sit under the generic
settings groups, not in feature-named menus.

## Sources and how much to trust them

- **Feature lists of the established 1.8.9 mods** (the most reliable input): Patcher (Sk1er), Chatting and
  OneConfig (Polyfrost), TabStats, and Hytils Reborn. Hytils Reborn now targets Fabric 1.21.4+ only, but its
  feature list is still a good map of what Hypixel players want.
- **Forum threads and reviews** about Lunar, Badlion and Feather: hypixel.net threads, Trustpilot,
  AlternativeTo. Many are years old and anecdotal. Treat them as signals, not facts.
- No Reddit threads came up in the searches, so Reddit sentiment is not represented here.

## What players complain about in mainstream clients, and the Alkaline answer

| Complaint | Where it came up | Alkaline's angle |
|---|---|---|
| Heavy RAM, GPU and network use; slow startup | Hypixel forum ("only gives good fps cause it uses all of your ram"), Trustpilot ("needlessly resource-hungry, slow startup") | Already a core goal. The title screen runs at about 270 MB RSS (measured on this machine). Make it visible: a small memory readout in Settings › Advanced, and a "Low memory" note in release copy. |
| Logged out often; crashes | Trustpilot, Hypixel threads | Robust token refresh and a clear "session expired, sign in" notification rather than silent failure. |
| The client changes the player's own files (Lunar replaced a user's Sodium) | Trustpilot | Never touch user-owned mods, packs or settings. Say so. |
| Pay-to-win perception; overpriced cosmetics | Trustpilot | No gameplay-affecting paid items, ever. Cosmetics, if any, stay purely visual and can be hidden client-side. |
| Few new mods; limited customization | Hypixel forum ("1 mod every month"), comparison sites | The plugin API is the answer; ship a few first-party plugins as showcases. |
| Freelook disabled on Hypixel | AlternativeTo listing | Respect server rules: Alkaline's freelook should obey a server-side disable signal and say why it is off. |
| No motion blur | One Hypixel thread | Cheap on Vulkan as an accumulation pass; off by default (it costs clarity). |

## Chat (beyond today's redesign)

The chat redesign shipped one surface for open and closed chat, stacked repeats (×N), and command
highlighting. Next candidates, roughly in order of value:

1. **Mention highlight.** Your name in a message tints the line and plays a soft ping. Nothing in the surveyed
   mods does this well, and it matters in parties and guilds.
2. **Copy a line.** Right-click (or Ctrl+click) copies its plain text. Chatting and Patcher both have it, and
   players expect it.
3. **Search the scrollback.** Ctrl+F inside open chat filters the lines.
4. **Timestamps on hover** rather than always on, which fits the "calm" rule better than Patcher's
   always-on option.
5. **Tabs:** All / Party / Guild / DM, or user rules by prefix or regex (Chatting). Possibly a plugin first.
6. **Safe clicks.** Show the command or URL a click will run before it runs (Patcher's "safe chat clicks"; links
   already ask).
7. **Chat heads.** A player's face before their message (Chatting). Optional.
8. **Filters** for spam classes such as ads, rank begging and lobby join messages (Hytils), as a plugin.
9. **Save a line as an image** to the clipboard (Chatting).

## HUD and PvP information

- **Armor durability warning:** a notification when a piece drops below a threshold. The Armor module shows
  durability but does not warn.
- **Absorption and golden-apple timers**, and an **ender pearl cooldown**.
- **Low-health cue:** a subtle edge vignette or pulse, off by default.
- **Protection percentage** in armor tooltips, and **numerical enchantment levels** (Patcher).
- **Hit colour:** a customizable damage tint on hit players.
- **Session stats:** kills, deaths, K/D, win streak and time played for this session (a HUD element or a
  card in the pause screen).
- **Opponent's held item and armor** in the Target HUD.
- **Per-server HUD profiles:** switch profile automatically by server address. Profiles exist already.

## Visual QoL (mostly cheap toggles; Patcher's most-used options)

- Fire overlay height and opacity; hide fire with Fire Resistance.
- Hurt-cam intensity, from vanilla down to none.
- FOV modifiers for sprinting, Speed and bows: separate sliders or off.
- Remove screen bobbing and map bobbing separately.
- Clean projectiles; a particle multiplier (always show crits and sharpness).
- Fullbright, off automatically in dimensions or with shaders where it would look wrong.
- 1.12-style farm selection boxes; static dropped items.
- Show your own nametag in third person.
- A **crosshair editor** (shape, size, gap, colour, outline, dot) with presets.

## Input, window and system

- **Unfocused FPS cap and unfocused volume** (Patcher). Saves battery and RAM pressure when tabbed out.
- **Borderless windowed fullscreen** and instant fullscreen toggling.
- **Raw mouse input** (SDL3 relative mode), if it is not already on by default.
- **Keybind conflict warnings** in Controls.
- **Disable hotbar scrolling** (some PvPers bind slots only).
- **Smart disconnect:** a "Reconnect" action on the disconnect screen, and on the pause card for the last
  server.
- **Click outside to close** inventories; an **inventory scale** option.

## Screenshots

- After capture, a quiet notification with **Copy**, **Open folder** and **Delete** actions (Patcher).
- A small screenshot browser in the menu, one level down (Settings or a gallery page). Optional.

## Hypixel-specific (better as first-party plugins than core)

- **Auto GG** with a custom message and delay; auto GL.
- **/play tab completion** and **/requeue**.
- **Tab stats** (Bedwars/Duels stars and FKDR in the tab list). Needs the player's own API key; Hypixel's
  API policy applies.
- **Height limit overlay** (Bedwars, The Bridge).
- **Hide game-start titles** and lobby NPCs.
- Keep automation conservative: Hypixel treats some auto-queue and macro behaviour as disallowed. Check the
  current rules before shipping anything that sends commands for the player.

## Bigger pieces already planned (for context)

Replay with an editing timeline, and the in-client Trainer (a fight bot). Two small pieces that would feed
both:

- **Kill-cam / last-fight clip:** keep the last 30 s of replay data in memory and save it with one key.
- **Training scenarios** for the Trainer: block-hit timing, W-tap rhythm, rod and bow practice. Each reports a
  score, like an aim trainer.

## Sources

- [Hypixel: Feather client vs Lunar thread](https://hypixel.net/threads/feather-client-op-better-than-lunar.4837754/page-5)
- [Hypixel: Feather or Lunar?](https://hypixel.net/threads/feather-client-or-lunar-client.5070390/page-3)
- [Hypixel: "lunar client is a joke"](https://hypixel.net/threads/lunar-client-is-a-joke.4623113/)
- [Hypixel: PvP clients thread](https://hypixel.net/threads/hypixel-pvp-clients.5808296/)
- [Hypixel: Good Forge 1.8.9 FPS and PvP mods](https://hypixel.net/threads/good-forge-1-8-9-fps-mods-and-pvp-mods.3667437/)
- [Trustpilot: Lunar Client reviews](https://pl.trustpilot.com/review/lunarclient.com)
- [AlternativeTo: Lunar Client](https://alternativeto.net/software/lunar-client/about)
- [Comparison: Lunar vs Badlion](https://www.fumora.net/lab/minecraft-client-comparison-lunar-badlion)
- [Patcher (Sk1er)](https://github.com/Sk1erLLC/Patcher)
- [Hytils Reborn (Polyfrost)](https://github.com/Polyfrost/Hytils-Reborn)
- [Chatting (Polyfrost)](https://modrinth.com/mod/chatting)
- [OneConfig (Polyfrost)](https://modrinth.com/mod/oneconfig)
- [TabStats](https://github.com/exejar/TabStats)
- [Bedwars Mini Client modpack](https://modrinth.com/project/EREfJpnv)
