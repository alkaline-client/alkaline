# Architecture decision 0028: Movement packet pacing while joining, checked against Grim

Status: accepted. Implemented 2026-11-07, checked against GrimAC 2.3.74 on a local Paper 1.8.8 server.

> Amended 2026-11-10: Applies to the legacy family (1.8.9); see [decision 0029](0029-multi-version-1-8-9-and-26-3.md).

## Context

Servers run predictive anticheats; a client that differs from vanilla gets its players set back or banned. The
first test was with Grim ([GrimAnticheat/Grim](https://github.com/GrimAnticheat/Grim)), with verbose output on.
The client was scripted through `--input-script` and the test ran on the development laptop (i3-8145U, UHD 620).

- **Movement:** walking, sprinting, sprint-jumping, strafing, sneaking, jumping and walking backwards, about 46
  blocks. Grim raised no movement or simulation flag.
- **Joining:** 5 of 6 sessions raised `Timer` and `TimerLimit` flags, 1 to 43 per session, within seconds of
  login and with no input. Both checks set the player back at 10 violations.

## Cause

- **What Grim's Timer allows:** each movement packet adds 50 ms to a balance. The balance may not pass the time
  the client's replies to Grim's window-confirmation transactions prove has elapsed, plus 120 ms. Grim sends a
  transaction about every 100 ms, so in steady play the balance sits 30–80 ms behind real time. Any frame that
  sends three or more ticks right after a fresh reply flags.
- **What breaks it while joining:** the render thread stalls several times:
  - building the game view, 0.5–0.9 s;
  - its first frame, 0.3 s (`GameView.beforeFrame` and compositor setup on first use);
  - streaming terrain in.

  Ticks run on the render thread, so each stall left a backlog. The backlog went out as bursts of 3–10 movement
  packets.
- **How this was traced:** opt-in, temporary tracing of sent movement packets, transaction receipts and replies,
  and loop stalls. Grim's `Timer` was then replayed offline over the trace, and the replay matched the flags Grim
  logged.
- **Ruled out:**
  - Server GC pauses (GC log): none over 40 ms at the flag times.
  - The client's transaction replies: they match vanilla 1.8.9.
  - Vanilla-style catch-up (all missed ticks, up to ten, in one frame): tried and reverted. It flagged in 4 of 4
    sessions, with more flags, because it bunches more ticks into a frame than Alkaline's spread catch-up does.

## Decision

- **Vanilla parity: no player update without its chunk.** In the 1.8.9 client jar, `EntityPlayerSP.onUpdate`
  (`bew.t_`) returns at once unless `world.isBlockLoaded(new BlockPos(posX, 0, posZ))`. It does not move the
  player and sends no movement packet. `PlaySession` sent movement every tick regardless. It now returns at the
  same point. Item use and digging, which vanilla runs from `Minecraft.runTick`, still tick.
- **No catch-up while the loading screen is up.** From the start of a play session until the world is shown,
  `ClientApp` runs at most one tick per frame and drops the backlog. The player cannot act behind the loading
  screen. Sending fewer packets never trips Timer, and Grim's `NegativeTimer` counts only time lost while moving
  (1.2 s of drift by default).

Outside joining, the spread catch-up stays as it was.

## Result

10 of 10 sessions without flags after the change:

- 5 idle joins;
- 2 full movement scripts with in-game window resizes, which stall 0.2–0.3 s;
- 3 sprint-jump runs.

## Not checked

- **Only Grim.** Other anticheats were not tested, and neither were large servers.
- **Only these moves.** Combat (reach, hit timing, knockback), item use, block placement, vehicles and fluids were
  not tested.
- **Long stalls in game.** A stall long enough to leave four or more ticks behind can still flag, for example a
  stall of half a second or more. Ticks running on the render thread is the root of this. A steady 20 Hz tick
  thread would remove it, but that is an architecture change and was set aside as riskier.
- **The setup.** The test server and scripts are outside the repository, in the tester's home directory. They are
  not a reproducible harness yet.
