package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.version.BlockTable;
import alkaline.version.VersionData;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Live integration test against real Minecraft 26.3 and 26.4 servers (Vanilla, Paper, or Purpur).
 *
 * <p>Activated by either:
 * <ul>
 *   <li>{@code ALKALINE_LIVE_SERVER_JAR=/path/to/server.jar} (with optional {@code ALKALINE_LIVE_RELEASE=26.3|26.4})
 *       -- launches the server in a temporary directory on a free loopback port, drives full survival gameplay
 *       (join, chunks, movement, digging, placing, entity combat, inventory, offhand, drop, chat), and stops it.</li>
 *   <li>{@code ALKALINE_LIVE_SERVER_PORT=<port>} -- connects to an already-running server on loopback.</li>
 * </ul>
 */
@Timeout(180)
class LiveModernServerTest {
    @Test
    void fullGameplayAgainstLive263Server() throws Exception {
        String serverJar = System.getenv("ALKALINE_LIVE_SERVER_JAR");
        String envPort = System.getenv("ALKALINE_LIVE_SERVER_PORT");
        String release = System.getenv("ALKALINE_LIVE_RELEASE");
        if (release == null || release.isBlank()) {
            release = (serverJar != null && serverJar.contains("26.4")) ? "26.4" : "26.3";
        }
        int port = envPort != null && !envPort.isEmpty() ? Integer.parseInt(envPort) : 0;
        Assumptions.assumeTrue((serverJar != null && !serverJar.isEmpty()) || port > 0,
                "Set ALKALINE_LIVE_SERVER_JAR or ALKALINE_LIVE_SERVER_PORT to run live server verification");
        runLiveTest(release, serverJar, port, "minecraft\\:flat");
    }

    @Test
    void fullGameplayAgainstLive264Server() throws Exception {
        String serverJar = System.getenv("ALKALINE_LIVE_264_SERVER_JAR");
        Assumptions.assumeTrue(serverJar != null && !serverJar.isEmpty(),
                "Set ALKALINE_LIVE_264_SERVER_JAR to run live 26.4 server verification");
        runLiveTest("26.4", serverJar, 0, "minecraft\\:normal");
    }

    private static void runLiveTest(String release, String serverJar, int port, String levelType) throws Exception {
        Process serverProcess = null;
        BufferedWriter serverIn = null;
        Path serverDir = null;
        List<String> serverErrors = new ArrayList<>();
        try {
            if (serverJar != null && !serverJar.isEmpty()) {
                Path jarPath = Path.of(serverJar).toAbsolutePath();
                assertTrue(Files.isRegularFile(jarPath), "Server jar not found: " + jarPath);
                port = freePort();
                serverDir = Files.createTempDirectory("alkaline-live-" + release + "-");
                Path vanillaCache = Path.of("../../.version-cache/" + release + "/server.jar").toAbsolutePath().normalize();
                if (!Files.isRegularFile(vanillaCache)) {
                    vanillaCache = Path.of(".version-cache/" + release + "/server.jar").toAbsolutePath().normalize();
                }
                if (Files.isRegularFile(vanillaCache) && !vanillaCache.equals(jarPath)) {
                    Path cacheDir = serverDir.resolve("cache");
                    Files.createDirectories(cacheDir);
                    Files.copy(vanillaCache, cacheDir.resolve("mojang_" + release + ".jar"));
                }
                Files.writeString(serverDir.resolve("eula.txt"), "eula=true\n");
                Files.writeString(serverDir.resolve("server.properties"), """
                        online-mode=false
                        white-list=false
                        enforce-whitelist=false
                        server-ip=127.0.0.1
                        server-port=%d
                        level-type=%s
                        spawn-protection=0
                        view-distance=6
                        simulation-distance=6
                        max-players=5
                        enable-status=true
                        enforce-secure-profile=false
                        gamemode=survival
                        difficulty=easy
                        """.formatted(port, levelType));
                String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
                ProcessBuilder pb = new ProcessBuilder(javaBin, "-Xmx1G", "-Xms512M", "-jar", jarPath.toString(), "--nogui");
                pb.directory(serverDir.toFile());
                pb.redirectErrorStream(true);
                serverProcess = pb.start();
                serverIn = new BufferedWriter(new OutputStreamWriter(serverProcess.getOutputStream(), StandardCharsets.UTF_8));

                CountDownLatch ready = new CountDownLatch(1);
                Process proc = serverProcess;
                Thread reader = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (line.contains("Done (") && line.contains("For help")) {
                                ready.countDown();
                            }
                            if (line.contains("ERROR") || line.contains("WARN") || line.contains("joined")
                                    || line.contains("lost connection") || line.contains("moved wrongly")
                                    || line.contains("moved too quickly") || line.contains("invalid")
                                    || line.contains("mismatch") || line.contains("Done (")) {
                                System.out.println("[SERVER " + release + "] " + line);
                            }
                            if (line.contains("moved wrongly") || line.contains("moved too quickly")
                                    || line.contains("mismatch") || line.contains("tried to attack an invalid")) {
                                synchronized (serverErrors) {
                                    serverErrors.add(line);
                                }
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }, "live-server-stdout");
                reader.setDaemon(true);
                reader.start();
                assertTrue(ready.await(90, TimeUnit.SECONDS), "Server failed to start within 90s");
            }

            runClientSession(release, "127.0.0.1", port, "AlkalineBot", serverIn, levelType.contains("flat"));
            synchronized (serverErrors) {
                System.out.println("LIVE" + release + " server warnings/mismatches=" + serverErrors);
                assertTrue(serverErrors.isEmpty(),
                        "Live " + release + " server flagged movement/digging mismatch: " + serverErrors);
            }
        } finally {
            if (serverIn != null) {
                try {
                    serverIn.write("stop\n");
                    serverIn.flush();
                } catch (IOException ignored) {
                }
            }
            if (serverProcess != null) {
                if (!serverProcess.waitFor(15, TimeUnit.SECONDS)) {
                    serverProcess.destroyForcibly();
                }
            }
            if (serverDir != null) {
                deleteTree(serverDir);
            }
        }
    }

    private static void runClientSession(String release, String host, int port, String user, BufferedWriter serverIn,
                                         boolean flatWorld) throws Exception {
        VersionData version = VersionData.load(release);
        BlockTable blocks = version.blocks();

        Map<String, Integer> eventCounts = new LinkedHashMap<>();
        List<String> unreadable = new ArrayList<>();
        AtomicReference<ModernSession.JoinGame> joinRef = new AtomicReference<>();
        AtomicReference<String> disconnectReason = new AtomicReference<>();
        AtomicBoolean spawned = new AtomicBoolean();
        AtomicInteger teleports = new AtomicInteger();
        AtomicInteger blockAcks = new AtomicInteger();
        AtomicInteger blockChanges = new AtomicInteger();
        AtomicInteger hurtAnims = new AtomicInteger();
        AtomicInteger damages = new AtomicInteger();
        List<String> chats = new ArrayList<>();

        try (ModernSession session = ModernSession.connect(version, host, port, "localhost", user, null, null,
                ServerPolicy.ACCEPT_CODE_OF_CONDUCT, ClientOptions.defaults(6))) {
            System.out.println("LIVE263 connected: brand=" + session.brand()
                    + " profile=" + session.profile().name()
                    + " biomes=" + session.registries().size("worldgen/biome")
                    + " features=" + session.features());

            ModernMovement movement = new ModernMovement(version, session.registries(), session.world(),
                    session.entities());
            ModernPicker picker = new ModernPicker(version);
            ModernCombat combat = new ModernCombat(version);
            ModernDigging digging = new ModernDigging(version, session.registries());
            ModernCooldowns cooldowns = new ModernCooldowns();
            int[] gameMode = {0};
            float[] yaw = {0f};
            float[] pitch = {0f};
            boolean[] loadedSent = {false};

            Runnable drain = () -> session.drainEvents(event -> {
                eventCounts.merge(event.getClass().getSimpleName(), 1, Integer::sum);
                try {
                    switch (event) {
                        case ModernSession.JoinGame j -> {
                            joinRef.set(j);
                            gameMode[0] = j.gameMode();
                            movement.setSelfEntityId(j.entityId());
                            movement.gameMode(j.gameMode());
                            movement.fastLava(j.type().fastLava());
                        }
                        case ModernSession.Teleport tp -> {
                            teleports.incrementAndGet();
                            movement.teleport(tp);
                            yaw[0] = movement.yaw();
                            pitch[0] = movement.pitch();
                            session.acceptTeleport(tp.id(), movement.x(), movement.y(), movement.z(), yaw[0], pitch[0]);
                            spawned.set(true);
                        }
                        case ModernSession.Disconnected d -> disconnectReason.set(d.reason());
                        case ModernSession.Unreadable u -> unreadable.add(u.packet() + ": " + u.reason());
                        case ModernSession.Attributes attr -> movement.attributes().apply(attr.snapshots());
                        case ModernSession.Abilities ab ->
                                movement.abilities(ab.flying(), ab.mayFly(), ab.flyingSpeed());
                        case ModernSession.Effect ef -> {
                            movement.effect(ef.effect(), ef.amplifier());
                            digging.effect(ef.effect(), ef.amplifier());
                        }
                        case ModernSession.SharedFlags sf -> movement.sharedFlags(sf.flags());
                        case ModernSession.Motion m -> movement.setMotion(m.x(), m.y(), m.z());
                        case ModernSession.Knockback k -> movement.addMotion(k.x(), k.y(), k.z());
                        case ModernSession.Border b -> b.applyTo(movement.border());
                        case ModernSession.Health h -> movement.food(h.food());
                        case ModernSession.Cooldown c -> cooldowns.apply(c);
                        case ModernSession.BlockChangedAck ack -> {
                            blockAcks.incrementAndGet();
                            digging.acknowledged(ack.sequence(), session.world());
                        }
                        case ModernSession.BlockChanged bc -> {
                            blockChanges.incrementAndGet();
                            digging.onServerBlockUpdate(bc.x(), bc.y(), bc.z(), bc.state());
                        }
                        case ModernSession.LivingFlags lf ->
                                combat.syncLivingFlags(lf.flags(), session.inventory(), movement);
                        case ModernSession.HurtAnimation ignored -> hurtAnims.incrementAndGet();
                        case ModernSession.Damage ignored -> damages.incrementAndGet();
                        case ModernSession.SystemChat sc -> chats.add(
                                sc.component() != null ? Text.legacy(sc.component()) : sc.text());
                        case ModernSession.PlayerChat pc -> chats.add(pc.text());
                        case ModernSession.GameEvent ge -> {
                            if (ge.type() == 3) {
                                gameMode[0] = (int) ge.value();
                                movement.gameMode(gameMode[0]);
                            }
                        }
                        default -> {
                        }
                    }
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            // 1. Wait for JoinGame + initial Teleport + chunks
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline
                    && (!spawned.get() || session.world().loadedColumns() < 9)
                    && disconnectReason.get() == null) {
                drain.run();
                if (spawned.get() && !loadedSent[0]
                        && session.world().isLoaded(Math.floorDiv((int) Math.floor(movement.x()), 16),
                        Math.floorDiv((int) Math.floor(movement.z()), 16))) {
                    loadedSent[0] = true;
                    session.sendPlayerLoaded();
                }
                Thread.sleep(20);
            }
            assertNullReason(disconnectReason.get());
            assertNotNull(joinRef.get(), "Expected JoinGame");
            assertTrue(spawned.get(), "Expected initial Teleport");
            assertTrue(session.world().loadedColumns() >= 9,
                    "Expected >=9 loaded chunks, got " + session.world().loadedColumns());
            if (!loadedSent[0]) {
                loadedSent[0] = true;
                session.sendPlayerLoaded();
            }

            double startX = movement.x();
            double startY = movement.y();
            double startZ = movement.z();
            int belowState = session.world().state((int) Math.floor(startX), (int) Math.floor(startY - 0.1),
                    (int) Math.floor(startZ));
            System.out.printf("LIVE263 spawned at (%.2f, %.2f, %.2f) chunks=%d below=%s(%d) mode=%d%n",
                    startX, startY, startZ, session.world().loadedColumns(),
                    blocks.name(blocks.blockOfState(belowState)), belowState, gameMode[0]);

            // 2. Tick physics for 30 ticks: settle, then walk forward + jump + sprint
            int teleportsBeforeWalk = teleports.get();
            for (int tick = 0; tick < 30; tick++) {
                drain.run();
                assertNullReason(disconnectReason.get());
                boolean forward = tick >= 5 && tick < 25;
                boolean jump = tick == 10;
                boolean sprint = tick >= 8 && tick < 20;
                combat.tick(session.inventory(), movement.attributes(), movement);
                cooldowns.tick();
                movement.tick(new ModernMovement.Input(forward, false, false, false, jump, false, sprint),
                        yaw[0], pitch[0]);
                session.sendMovement(movement);
                session.sendTickEnd();
                session.entities().tick();
                Thread.sleep(50);
            }
            drain.run();
            assertNullReason(disconnectReason.get());
            double movedDist = Math.hypot(movement.x() - startX, movement.z() - startZ);
            System.out.printf("LIVE263 after walk: pos=(%.2f, %.2f, %.2f) dist=%.2f onGround=%s extraTeleports=%d%n",
                    movement.x(), movement.y(), movement.z(), movedDist, movement.onGround(),
                    teleports.get() - teleportsBeforeWalk);
            if (!flatWorld) {
                // On a normal multi-biome world, verify 26.4 per-block biomes, updated components, particles, and offhand swap.
                if (serverIn != null) {
                    serverIn.write("give " + user + " minecraft:apple[minecraft:tooltip_display={hide_tooltip:true},minecraft:consumable={consume_seconds:1.5}] 2\n");
                    serverIn.write("particle minecraft:bubble_column_up ~ ~2 ~ 0 0 0 0 1 force\n");
                    serverIn.write("particle minecraft:current_down ~ ~2 ~ 0 0 0 0 1 force\n");
                    serverIn.flush();
                    for (int t = 0; t < 20; t++) {
                        drain.run();
                        assertNullReason(disconnectReason.get());
                        movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                        session.sendMovement(movement);
                        session.sendTickEnd();
                        session.entities().tick();
                        Thread.sleep(50);
                    }
                    // Verify apple arrived and offhand swap (Action 8 in 26.4!) actually moves it to offhand
                    int appleSlot = -1;
                    for (int s = 0; s < 9; s++) {
                        ModernItemStack st = session.inventory().hotbar(s);
                        if (st != null && "apple".equals(version.registries().get("item").name(st.item()))) {
                            appleSlot = s;
                            break;
                        }
                    }
                    assertTrue(appleSlot >= 0, "Expected custom consumable+tooltip_display apple in hotbar");
                    session.selectHotbar(appleSlot);
                    session.swapOffhand();
                    for (int t = 0; t < 15 && session.inventory().playerSlot(ModernInventory.OFFHAND) == null; t++) {
                        drain.run();
                        movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                        session.sendMovement(movement);
                        session.sendTickEnd();
                        Thread.sleep(50);
                    }
                    assertNotNull(session.inventory().playerSlot(ModernInventory.OFFHAND),
                            "Expected 26.4 swapOffhand (Action 8) to move item to offhand slot");
                }
                session.sendChat("/help");
                for (int t = 0; t < 12; t++) {
                    drain.run();
                    movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                    session.sendMovement(movement);
                    session.sendTickEnd();
                    Thread.sleep(50);
                }
                assertNullReason(disconnectReason.get());
                System.out.println("LIVE" + release + " unreadable=" + unreadable);
                System.out.println("LIVE" + release + " events=" + eventCounts);
                assertTrue(unreadable.isEmpty(), "Unreadable packets from live " + release + " server: " + unreadable);
                assertFalse(chats.isEmpty(), "Expected system chat response from /help");
                return;
            }
            assertTrue(movedDist > 1.0, "Expected movement >1 block, moved " + movedDist);
            assertEquals(0, teleports.get() - teleportsBeforeWalk,
                    "Unexpected server rubberband teleports: " + (teleports.get() - teleportsBeforeWalk));

            // 3. Look straight down and break the block directly under our feet in survival
            pitch[0] = 89.0f;
            movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
            session.sendMovement(movement);
            session.sendTickEnd();
            Thread.sleep(50);
            drain.run();

            ModernPicker.Pick pick = picker.pick(session.world(), session.entities(),
                    movement.x(), movement.eyeY(), movement.z(), yaw[0], pitch[0],
                    movement.attributes(), session.inventory().heldItem(), gameMode[0] == 1);
            System.out.println("LIVE263 picker looking down: " + pick);
            assertTrue(pick.hitBlock(), "Expected BlockHit looking down, got " + pick);
            ModernPicker.BlockHit bh = pick.block();
            int targetStateBefore = session.world().state(bh.x(), bh.y(), bh.z());
            int acksBefore = blockAcks.get();

            boolean started = digging.startDestroyBlock(session, session.world(), session.inventory(),
                    movement.attributes(), movement, bh.x(), bh.y(), bh.z(), bh.direction(), gameMode[0]);
            assertTrue(started, "Expected digging to start");
            session.sendPunch();

            for (int t = 0; t < 45 && digging.isDestroying(); t++) {
                drain.run();
                assertNullReason(disconnectReason.get());
                digging.continueDestroyBlock(session, session.world(), session.inventory(),
                        movement.attributes(), movement, bh.x(), bh.y(), bh.z(), bh.direction(), gameMode[0]);
                if (t % 4 == 0) {
                    session.sendPunch();
                }
                movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                session.sendMovement(movement);
                session.sendTickEnd();
                Thread.sleep(50);
            }
            for (int t = 0; t < 12; t++) {
                drain.run();
                movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                session.sendMovement(movement);
                session.sendTickEnd();
                Thread.sleep(50);
            }
            int targetStateAfter = session.world().state(bh.x(), bh.y(), bh.z());
            System.out.printf("LIVE263 dig (%d,%d,%d): state %d -> %d, blockAcks=%d, blockChanges=%d%n",
                    bh.x(), bh.y(), bh.z(), targetStateBefore, targetStateAfter,
                    blockAcks.get() - acksBefore, blockChanges.get());
            assertTrue(blockAcks.get() > acksBefore, "Expected BlockChangedAck from live 26.3 server");
            assertEquals(0, targetStateAfter,
                    "Expected dug block to become air (0) on live server, got " + targetStateAfter);

            // 4. If we control the server console: test item grant, block placement, entity spawn + combat attack, offhand swap, drop
            if (serverIn != null) {
                // Place a cobblestone block right back into the dug hole (on top of the dirt below it) to test use_item_on!
                serverIn.write("give " + user + " minecraft:cobblestone 16\n");
                serverIn.flush();
                for (int t = 0; t < 20 && session.inventory().heldItem() == null; t++) {
                    drain.run();
                    movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                    session.sendMovement(movement);
                    session.sendTickEnd();
                    Thread.sleep(50);
                }
                // Step back 1.5 blocks onto flat grass, or jump out, and summon pig in clear line of sight on the grass
                double pigX = movement.x();
                double pigY = bh.y() + 1.0;
                double pigZ = movement.z() + 2.0;
                // Jump + walk onto the rim before summoning pig so we have clear LOS above the dug block
                serverIn.write("give " + user + " minecraft:diamond_sword 1\n");
                serverIn.write(String.format("summon minecraft:pig %.2f %.2f %.2f {NoAI:1b}%n", pigX, pigY + 0.5, pigZ));
                serverIn.flush();
                // Wait for pig entity & select diamond sword slot
                ModernEntities.Entity pig = null;
                int swordSlot = -1;
                for (int t = 0; t < 35; t++) {
                    drain.run();
                    movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                    session.sendMovement(movement);
                    session.sendTickEnd();
                    session.entities().tick();
                    for (ModernEntities.Entity e : session.entities().all()) {
                        if (e.id() != session.playerEntityId()
                                && Math.hypot(e.x() - pigX, e.z() - pigZ) < 1.5) {
                            pig = e;
                            break;
                        }
                    }
                    if (swordSlot < 0) {
                        for (int s = 0; s < 9; s++) {
                            ModernItemStack st = session.inventory().hotbar(s);
                            if (st != null && "diamond_sword".equals(version.registries().get("item").name(st.item()))) {
                                swordSlot = s;
                                session.selectHotbar(s);
                                break;
                            }
                        }
                    }
                    if (pig != null && swordSlot >= 0) {
                        break;
                    }
                    Thread.sleep(50);
                }
                assertNotNull(pig, "Expected summoned pig in ModernEntities");
                // Aim at pig's upper body (clear of hole rim)
                double dx = pig.x() - movement.x();
                double dy = (pig.y() + pig.height() * 0.75) - movement.eyeY();
                double dz = pig.z() - movement.z();
                yaw[0] = (float) Math.toDegrees(Math.atan2(-dx, dz));
                pitch[0] = Math.clamp((float) Math.toDegrees(-Math.atan2(dy, Math.hypot(dx, dz))), -90f, 90f);
                movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                session.sendMovement(movement);
                session.sendTickEnd();

                ModernPicker.Pick entityPick = picker.pick(session.world(), session.entities(),
                        movement.x(), movement.eyeY(), movement.z(), yaw[0], pitch[0],
                        movement.attributes(), session.inventory().heldItem(), gameMode[0] == 1);
                System.out.println("LIVE263 entity pick: " + entityPick + " held=" + session.inventory().heldItem());
                assertTrue(entityPick.hitEntity(), "Expected EntityHit on summoned pig, got " + entityPick);
                int hurtsBefore = hurtAnims.get();
                int dmgBefore = damages.get();
                for (int c = 0; c < 20; c++) {
                    combat.tick(session.inventory(), movement.attributes(), movement);
                }
                ModernCombat.AttackKind kind = combat.tryAttack(session.inventory().heldItem(),
                        entityPick.entity().entity(), movement.attributes(), cooldowns, false);
                assertEquals(ModernCombat.AttackKind.ENTITY, kind);
                session.sendAttack(entityPick.entity().entity().id());
                session.sendPunch();
                for (int t = 0; t < 12; t++) {
                    drain.run();
                    movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                    session.sendMovement(movement);
                    session.sendTickEnd();
                    Thread.sleep(50);
                }
                System.out.printf("LIVE263 combat attack: hurtAnims=%d damages=%d%n",
                        hurtAnims.get() - hurtsBefore, damages.get() - dmgBefore);
                assertTrue(hurtAnims.get() > hurtsBefore || damages.get() > dmgBefore,
                        "Expected HurtAnimation or Damage packet after attacking pig on live 26.3 server");

                // Select cobblestone slot and place a block onto the side/top of a nearby grass block
                int cobbleSlot = -1;
                for (int s = 0; s < 9; s++) {
                    ModernItemStack st = session.inventory().hotbar(s);
                    if (st != null && "cobblestone".equals(version.registries().get("item").name(st.item()))) {
                        cobbleSlot = s;
                        break;
                    }
                }
                if (cobbleSlot >= 0) {
                    session.selectHotbar(cobbleSlot);
                    int placeX = bh.x() + 2;
                    int placeY = bh.y();
                    int placeZ = bh.z();
                    int stateAboveBefore = session.world().state(placeX, placeY + 1, placeZ);
                    int placeAcksBefore = blockAcks.get();
                    session.sendUseItemOn(ModernSession.HAND_MAIN, placeX, placeY, placeZ, 1,
                            0.5f, 1.0f, 0.5f, false, false, digging.nextSequence());
                    for (int t = 0; t < 10; t++) {
                        drain.run();
                        movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                        session.sendMovement(movement);
                        session.sendTickEnd();
                        Thread.sleep(50);
                    }
                    int stateAboveAfter = session.world().state(placeX, placeY + 1, placeZ);
                    System.out.printf("LIVE263 place (%d,%d,%d): state %d -> %d, blockAcks=%d%n",
                            placeX, placeY + 1, placeZ, stateAboveBefore, stateAboveAfter,
                            blockAcks.get() - placeAcksBefore);
                    assertTrue(blockAcks.get() > placeAcksBefore, "Expected BlockChangedAck after block placement");
                    assertTrue(stateAboveAfter != 0, "Expected placed cobblestone block on live server");
                }

                // Offhand swap + drop held
                session.swapOffhand();
                session.dropHeld(false);
            }

            // 5. Command /help and final health check
            session.sendPunch();
            session.sendChat("/help");
            for (int t = 0; t < 10; t++) {
                drain.run();
                movement.tick(ModernMovement.Input.NONE, yaw[0], pitch[0]);
                session.sendMovement(movement);
                session.sendTickEnd();
                Thread.sleep(50);
            }
            assertNullReason(disconnectReason.get());
            System.out.println("LIVE263 unreadable=" + unreadable);
            System.out.println("LIVE263 chats=" + chats.size() + " entities=" + session.entities().all().size());
            System.out.println("LIVE263 events=" + eventCounts);
            assertTrue(unreadable.isEmpty(), "Unreadable packets from live 26.3 server: " + unreadable);
            assertFalse(chats.isEmpty(), "Expected system chat response from /help");
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static void deleteTree(Path root) {
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {
        }
    }

    private static void assertNullReason(String reason) {
        if (reason != null) {
            throw new AssertionError("Disconnected by live 26.3 server: " + reason);
        }
    }
}
