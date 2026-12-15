package alkaline.diagnostics;

import alkaline.protocol.modern.ClientOptions;
import alkaline.protocol.modern.ModernMovement;
import alkaline.protocol.modern.ModernMovement.Input;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.ServerPolicy;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.List;

/**
 * Joins a 26.3+ server in offline mode and moves with {@link ModernMovement} through a course it builds with
 * commands: walking, sprint-jumping and sneaking on the ground, then water, a ladder, a cobweb, a bubble column,
 * slime, scaffolding, honey, powder snow, lava, an elytra glide and creative flight. Every tick goes out through
 * {@link ModernSession#sendMovement} and Client Tick End, as vanilla's client tick does.
 *
 * <p>The server answers movement it rejects with a teleport back, so a teleport the check did not ask for counts
 * as a correction. An anticheat that alerts operators in chat (Grim) is counted too: any chat line that says a
 * player "failed" a check. The check passes with no corrections and no alerts. The name must be an operator.
 */
final class ModernMoveCheck {
    private ModernMoveCheck() {
    }

    private record Step(String name, int ticks, Input input, float yawTurn, float pitch) {
        Step(String name, int ticks, Input input) {
            this(name, ticks, input, 0, 0);
        }
    }

    /** A place on the course: commands that build it, where to stand, and what to do there. */
    private record Station(String name, List<String> build, double x, double y, double z, float yaw,
                           boolean elytra, Step... steps) {
    }

    private static Input keys(boolean forward, boolean jump, boolean shift, boolean sprint) {
        return new Input(forward, false, false, false, jump, shift, sprint);
    }

    /** ALKALINE_MOVE_CHECK_TRACE: print the ticks after each correction. */
    private static final boolean TRACE = System.getenv("ALKALINE_MOVE_CHECK_TRACE") != null;

    private static final Input NONE = Input.NONE;
    private static final Input WALK = keys(true, false, false, false);
    private static final Input JUMP = keys(false, true, false, false);
    private static final Input SHIFT = keys(false, false, true, false);
    private static final Input SPRINT = keys(true, false, false, true);

    private static final Step[] GROUND = {
        new Step("stand", 20, NONE),
        new Step("walk", 40, WALK),
        new Step("sprint-jump", 60, keys(true, true, false, true)),
        new Step("turn and walk", 40, WALK, 4.5F, 0),
        new Step("sneak", 40, keys(true, false, true, false)),
        new Step("strafe", 30, new Input(false, false, true, false, false, false, false)),
        new Step("stop", 20, NONE),
        new Step("jump in place", 20, JUMP),
        new Step("settle", 20, NONE),
    };

    private static final Station START = new Station("start", List.of(), 0.5, -60, -40.5, 0, false);

    // The flat world's grass is at y -61; the course runs along +x from x 20.
    private static final Station[] COURSE = {
        new Station("water", List.of("fill 20 -61 0 30 -57 10 minecraft:water"), 25.5, -58, 5.5, 0, false,
                new Step("sink", 40, NONE),
                new Step("swim", 50, SPRINT),
                new Step("swim down", 20, SPRINT, 0, 40),
                new Step("surface", 50, JUMP),
                new Step("tread", 30, NONE),
                new Step("dive", 20, SHIFT)),
        new Station("ladder", List.of("fill 40 -60 3 40 -48 3 minecraft:stone",
                "fill 40 -60 2 40 -48 2 minecraft:ladder[facing=north]"), 40.5, -60, 1.5, 0, false,
                new Step("climb", 60, WALK),
                new Step("hold", 20, SHIFT),
                new Step("slide", 30, NONE)),
        new Station("cobweb", List.of("fill 50 -60 0 50 -57 0 minecraft:cobweb"), 50.5, -56, 0.5, 0, false,
                new Step("fall in", 60, NONE),
                new Step("walk out", 30, WALK)),
        new Station("bubble column", List.of("fill 59 -61 -1 61 -50 1 minecraft:glass",
                "setblock 60 -61 0 minecraft:soul_sand", "fill 60 -60 0 60 -51 0 minecraft:water",
                "setblock 60 -50 0 minecraft:air"), 60.5, -60, 0.5, 0, false,
                new Step("rise", 60, NONE)),
        new Station("slime", List.of("fill 70 -61 0 72 -61 2 minecraft:slime_block"), 71.5, -48, 1.5, 0, false,
                new Step("bounce", 80, NONE),
                new Step("land", 40, SHIFT),
                new Step("walk on slime", 20, WALK)),
        new Station("scaffolding", List.of("setblock 80 -60 0 minecraft:scaffolding[distance=0]",
                "setblock 80 -59 0 minecraft:scaffolding[distance=0]"), 80.5, -58, 0.5, 0, false,
                new Step("stand on top", 20, NONE),
                new Step("descend", 40, SHIFT),
                new Step("climb", 40, JUMP)),
        new Station("honey", List.of("fill 90 -60 1 90 -48 1 minecraft:honey_block"), 90.5, -47, 0.5, 0, false,
                new Step("slide", 60, WALK)),
        new Station("powder snow", List.of("fill 100 -63 0 100 -61 0 minecraft:powder_snow"), 100.5, -60, 0.5, 0,
                false,
                new Step("sink", 40, NONE),
                new Step("climb", 40, JUMP),
                new Step("walk out", 20, WALK)),
        new Station("lava", List.of("effect give @s minecraft:fire_resistance 120 0 true",
                "fill 110 -61 0 116 -60 6 minecraft:lava"), 113.5, -59, 3.5, 0, false,
                new Step("sink", 30, NONE),
                new Step("wade", 40, WALK),
                new Step("jump", 30, JUMP)),
        new Station("elytra", List.of("item replace entity @s armor.chest with minecraft:elytra"), 0.5, 0, 60.5, 0,
                true,
                new Step("fall", 5, NONE),
                new Step("open", 1, JUMP),
                new Step("glide", 120, NONE, 0, 15),
                new Step("land", 20, NONE)),
    };

    private static final Step[] FLIGHT = {
        new Step("double-tap", 1, JUMP),
        new Step("double-tap", 1, NONE),
        new Step("double-tap", 1, JUMP),
        new Step("rise", 20, JUMP),
        new Step("fly forward", 40, SPRINT),
        new Step("descend", 60, SHIFT),
        new Step("land", 20, NONE),
    };

    private static final class State {
        boolean placed;
        boolean loaded;
        boolean started;
        int trace;
        boolean mayFly;
        int expectedTeleports;
        int corrections;
        int alerts;
        String gone;
    }

    static int run(String address, String username, String versionId, String only) {
        String host = address;
        int port = 25565;
        int colon = address.lastIndexOf(':');
        if (colon > 0) {
            host = address.substring(0, colon);
            port = Integer.parseInt(address.substring(colon + 1));
        }
        VersionData version = VersionData.load(versionId);
        try (ModernSession session = ModernSession.connect(version, host, port, host, username, null, null,
                ServerPolicy.ACCEPT_CODE_OF_CONDUCT, ClientOptions.defaults(4))) {
            ModernMovement movement = new ModernMovement(version, session.registries(), session.world());
            State state = new State();
            long deadline = System.nanoTime() + 20_000_000_000L;
            // a second in a loaded chunk before the course starts: the server sends health after placing the
            // player, and a player that an earlier run left dead respawns and is placed again
            for (int settled = 0; settled < 20 && state.gone == null && System.nanoTime() < deadline; ) {
                if (state.loaded) {
                    wait(session, movement, state, 1, movement.yaw());
                    settled++;
                    continue;
                }
                settled = 0;
                drain(session, movement, state);
                if (state.placed && loadedAt(session, movement.x(), movement.z())) {
                    state.loaded = true;
                    session.sendPlayerLoaded();
                }
                sleepTick();
            }
            state.started = state.loaded;
            if (!state.loaded) {
                System.out.println("Never placed in a loaded chunk: " + state.gone);
                return 1;
            }
            System.out.printf("Placed at %.3f %.3f %.3f%n", movement.x(), movement.y(), movement.z());
            float[] yaw = {movement.yaw()};
            command(session, state, "gamemode survival", false);
            command(session, state, "difficulty peaceful", false);
            String extra = System.getenv("ALKALINE_MOVE_CHECK_COMMANDS");  // e.g. "grim debug Alkaline"
            for (String line : extra == null ? new String[0] : extra.split(";")) {
                if (!line.isBlank()) {
                    command(session, state, line.strip(), false);
                }
            }
            if (only == null) {
                // a known open spot, away from the course, whatever the last run left behind
                yaw[0] = 0;
                teleportTo(session, movement, state, START);
                wait(session, movement, state, 10, yaw[0]);
                runScript(session, movement, state, GROUND, yaw);
            }
            for (Station station : COURSE) {
                if (state.gone != null) {
                    break;
                }
                if (only != null && !station.name().contains(only)) {
                    continue;
                }
                // go there first: commands cannot build in chunks the server has not loaded around the player
                yaw[0] = station.yaw();
                teleportTo(session, movement, state, station);
                for (String build : station.build()) {
                    command(session, state, build, false);
                }
                wait(session, movement, state, 10, yaw[0]);
                movement.equipment(station.elytra(), false);
                teleportTo(session, movement, state, station);
                if (!station.elytra()) {
                    wait(session, movement, state, 10, yaw[0]);
                }
                System.out.printf("-- %s at %.2f %.2f %.2f%n", station.name(), movement.x(), movement.y(),
                        movement.z());
                runScript(session, movement, state, station.steps(), yaw);
                if (station.elytra()) {
                    command(session, state, "item replace entity @s armor.chest with minecraft:air", false);
                    movement.equipment(false, false);
                }
            }
            command(session, state, only == null ? "gamemode creative" : "gamemode survival", false);
            for (int tick = 0; tick < 20 && !state.mayFly && only == null; tick++) {
                tick(session, movement, state, NONE, yaw[0], 0);
            }
            if (only != null) {
                System.out.println("Only " + only + " was run.");
            } else if (state.mayFly) {
                System.out.println("-- creative flight");
                runScript(session, movement, state, FLIGHT, yaw);
            } else {
                System.out.println("No creative mode (is the name an operator?); flight not checked.");
            }
            command(session, state, "gamemode survival", false);
            wait(session, movement, state, 20, yaw[0]);
            System.out.printf("Corrections: %d; anticheat alerts: %d; ended at %.3f %.3f %.3f%s%n", state.corrections,
                    state.alerts, movement.x(), movement.y(), movement.z(),
                    state.gone == null ? "" : "; stopped: " + state.gone);
            return state.corrections == 0 && state.alerts == 0 && state.gone == null ? 0 : 1;
        } catch (IOException failure) {
            System.err.println("Connection failed: " + failure.getMessage());
            return 1;
        }
    }

    private static void teleportTo(ModernSession session, ModernMovement movement, State state, Station station)
            throws IOException {
        command(session, state, String.format("tp @s %.2f %.2f %.2f %.1f 0", station.x(), station.y(),
                station.z(), station.yaw()), true);
        for (int tick = 0; tick < 100 && (state.expectedTeleports > 0
                || !loadedAt(session, movement.x(), movement.z())); tick++) {
            tick(session, movement, state, NONE, station.yaw(), 0);
        }
    }

    private static boolean loadedAt(ModernSession session, double x, double z) {
        return session.world().isLoaded(Math.floorDiv((int) Math.floor(x), 16), Math.floorDiv((int) Math.floor(z), 16));
    }

    private static void command(ModernSession session, State state, String command, boolean teleports)
            throws IOException {
        if (teleports) {
            state.expectedTeleports++;
        }
        session.sendChatCommand(command);
    }

    private static void wait(ModernSession session, ModernMovement movement, State state, int ticks, float yaw)
            throws IOException {
        for (int tick = 0; tick < ticks && state.gone == null; tick++) {
            tick(session, movement, state, NONE, yaw, 0);
        }
    }

    private static void runScript(ModernSession session, ModernMovement movement, State state, Step[] script,
                                  float[] yaw) throws IOException {
        for (Step step : script) {
            double startX = movement.x();
            double startY = movement.y();
            double startZ = movement.z();
            double peak = startY;
            double low = startY;
            for (int tick = 0; tick < step.ticks() && state.gone == null; tick++) {
                yaw[0] += step.yawTurn();
                tick(session, movement, state, step.input(), yaw[0], step.pitch());
                peak = Math.max(peak, movement.y());
                low = Math.min(low, movement.y());
            }
            System.out.printf("%tT %-14s moved %6.3f across, %+7.3f up (range %+.3f..%+.3f); %s%s%s%s%s "
                            + "corrections %d, alerts %d%n", System.currentTimeMillis(), step.name(),
                    Math.hypot(movement.x() - startX, movement.z() - startZ), movement.y() - startY,
                    low - startY, peak - startY, movement.onGround() ? "ground " : "",
                    movement.inWater() ? "water " : movement.inLava() ? "lava " : "",
                    movement.swimming() ? "swimming " : movement.fallFlying() ? "gliding "
                            : movement.flying() ? "flying " : "",
                    movement.sprinting() ? "sprinting " : "", movement.pose().name().toLowerCase(),
                    state.corrections, state.alerts);
        }
    }

    private static void tick(ModernSession session, ModernMovement movement, State state, Input input, float yaw,
                             float pitch) throws IOException {
        drain(session, movement, state);
        movement.tick(input, yaw, pitch);
        if (state.trace > 0) {
            state.trace--;
            System.out.printf("  tick: at %.4f %.4f %.4f moving %.4f %.4f %.4f, pongs %d%s%n", movement.x(),
                    movement.y(), movement.z(), movement.motionX(), movement.motionY(), movement.motionZ(),
                    session.pongs(), loadedAt(session, movement.x(), movement.z()) ? "" : " (chunk not loaded)");
        }
        session.sendMovement(movement);
        session.sendTickEnd();
        sleepTick();
    }

    private static void drain(ModernSession session, ModernMovement movement, State state) {
        session.drainEvents(event -> {
            try {
                switch (event) {
                    case ModernSession.Teleport teleport -> {
                        if (state.expectedTeleports > 0) {
                            state.expectedTeleports--;
                            System.out.printf("Teleport to %.3f %.3f %.3f (relative %d, motion %.4f %.4f %.4f) from "
                                    + "%.3f %.3f %.3f moving %.4f %.4f %.4f%n", teleport.x(), teleport.y(),
                                    teleport.z(), teleport.relative(), teleport.motionX(), teleport.motionY(),
                                    teleport.motionZ(), movement.x(), movement.y(), movement.z(),
                                    movement.motionX(), movement.motionY(), movement.motionZ());
                            state.trace = TRACE ? 12 : 0;
                        } else if (state.loaded) {
                            state.corrections++;
                            System.out.printf("Correction %d: server moved the player from %.3f %.3f %.3f to %.3f %.3f "
                                    + "%.3f (relative %d, motion %.4f %.4f %.4f; was moving %.4f %.4f %.4f)%n",
                                    teleport.id(), movement.x(), movement.y(), movement.z(),
                                    teleport.x(), teleport.y(), teleport.z(), teleport.relative(),
                                    teleport.motionX(), teleport.motionY(), teleport.motionZ(),
                                    movement.motionX(), movement.motionY(), movement.motionZ());
                            state.trace = TRACE ? 12 : 0;
                        }
                        movement.teleport(teleport);
                        if (!state.loaded) {
                            System.out.printf("Teleport %d to %.3f %.3f %.3f (relative %d), accepting at %.3f %.3f "
                                    + "%.3f%n", teleport.id(), teleport.x(), teleport.y(), teleport.z(),
                                    teleport.relative(), movement.x(), movement.y(), movement.z());
                        }
                        state.placed = true;
                        session.acceptTeleport(teleport.id(), movement.x(), movement.y(), movement.z(),
                                movement.yaw(), movement.pitch());
                    }
                    case ModernSession.JoinGame join -> {
                        movement.gameMode(join.gameMode());
                        movement.fastLava(join.type().fastLava());
                    }
                    case ModernSession.Respawn respawn -> {
                        movement.gameMode(respawn.gameMode());
                        movement.fastLava(respawn.type().fastLava());
                    }
                    case ModernSession.GameEvent game when game.type() == 3 -> movement.gameMode((int) game.value());
                    case ModernSession.Health health -> {
                        movement.food(health.food());
                        if (health.health() <= 0) {
                            // a player left dead by an earlier run respawns first; a death on the course fails
                            if (state.started && state.gone == null) {
                                state.gone = "died";
                            } else if (!state.started) {
                                state.placed = false;  // wait for the respawn's teleport
                                state.loaded = false;
                            }
                            session.sendRespawn();
                        }
                    }
                    case ModernSession.Attributes attributes -> movement.attributes().apply(attributes.snapshots());
                    case ModernSession.Motion motion -> movement.setMotion(motion.x(), motion.y(), motion.z());
                    case ModernSession.Knockback push -> movement.addMotion(push.x(), push.y(), push.z());
                    case ModernSession.Abilities abilities -> {
                        movement.abilities(abilities.flying(), abilities.mayFly(), abilities.flyingSpeed());
                        state.mayFly = abilities.mayFly();
                    }
                    case ModernSession.Effect effect -> movement.effect(effect.effect(), effect.amplifier());
                    case ModernSession.SharedFlags flags -> movement.sharedFlags(flags.flags());
                    case ModernSession.Border border -> border.applyTo(movement.border());
                    case ModernSession.ChunkLoaded loaded -> {
                        if (state.trace > 0 && loaded.chunkX() == Math.floorDiv((int) Math.floor(movement.x()), 16)
                                && loaded.chunkZ() == Math.floorDiv((int) Math.floor(movement.z()), 16)) {
                            System.out.println("  the player's chunk arrived; pongs so far " + session.pongs());
                        }
                    }
                    case ModernSession.SystemChat chat -> {
                        if (chat.text().startsWith("commands.")) {
                            // feedback of the check's own commands (a fill fails when the station already exists)
                        } else if (chat.text().toLowerCase().contains("failed")) {
                            state.alerts++;
                            System.out.println("ALERT: " + chat.text());
                        } else {
                            System.out.println("Chat: " + chat.text());
                        }
                    }
                    case ModernSession.Disconnected disconnected -> state.gone = disconnected.reason();
                    default -> {
                    }
                }
            } catch (IOException failure) {
                state.gone = failure.getMessage();
            }
        });
    }

    private static void sleepTick() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
