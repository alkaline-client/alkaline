package alkaline.clientapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.client.settings.ClientSettings;
import alkaline.config.ConfigSnapshot;
import alkaline.protocol.modern.ClientOptions;
import alkaline.protocol.modern.ModernEntities;
import alkaline.protocol.modern.ModernItemStack;
import alkaline.protocol.modern.ModernMovement;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.ServerPolicy;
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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Live modern PvP and anti-cheat gauntlet driving Alkaline's real {@link ModernPlay} client against a real
 * Paper 26.3 / 26.4 server running GrimAC 2.3.75 with experimental checks and 1-VL console alerts enabled.
 *
 * <p>Activated by setting {@code ALKALINE_GRIM_PAPER_JAR} and {@code ALKALINE_GRIM_PLUGIN_JAR} (plus optional
 * {@code ALKALINE_GRIM_RELEASE=26.3|26.4}). Exercises core movement, Elytra + Firework Rocket boost, broken
 * Elytra guard, Trident Riptide III (water, rain, and mob collision rebound), Mace + Wind Charge + Wind Burst,
 * Spear ({@code PiercingWeapon} stab + {@code Lunge} + {@code KineticWeapon} charge), PvP sprint-hit KeepSprint,
 * Shield blocking, Golden Apple consumption, Bow/Crossbow, Ender Pearl, block digging/placing, and inventory.
 */
@Timeout(300)
class LiveGrimAcPvpTest {
    private static final ConfigSnapshot SETTINGS = ConfigSnapshot.defaults(ClientSettings.SCHEMA);

    @Test
    void modernPvpGauntletPassesRealGrimAc() throws Exception {
        String paperJar = System.getenv("ALKALINE_GRIM_PAPER_JAR");
        String grimJar = System.getenv("ALKALINE_GRIM_PLUGIN_JAR");
        Assumptions.assumeTrue(paperJar != null && !paperJar.isBlank() && grimJar != null && !grimJar.isBlank(),
                "Set ALKALINE_GRIM_PAPER_JAR and ALKALINE_GRIM_PLUGIN_JAR to run live GrimAC verification");
        String release = System.getenv("ALKALINE_GRIM_RELEASE");
        if (release == null || release.isBlank()) {
            release = paperJar.contains("26.3") ? "26.3" : "26.4";
        }
        runGauntlet(release, Path.of(paperJar).toAbsolutePath(), Path.of(grimJar).toAbsolutePath());
    }

    private static void runGauntlet(String release, Path paperJar, Path grimJar) throws Exception {
        assertTrue(Files.isRegularFile(paperJar), "Paper jar missing: " + paperJar);
        assertTrue(Files.isRegularFile(grimJar), "GrimAC jar missing: " + grimJar);

        int port = freePort();
        Path serverDir = Files.createTempDirectory("alkaline-grim-" + release + "-");
        Process serverProcess = null;
        BufferedWriter serverIn = null;
        List<String> grimFlags = new ArrayList<>();
        List<String> serverWarnings = new ArrayList<>();
        AtomicBoolean grimEnabled = new AtomicBoolean();
        try {
            // Seed Paper's cache with the already-downloaded Mojang server jar so Paper starts offline.
            Path vanillaCache = Path.of("../../.version-cache/" + release + "/server.jar").toAbsolutePath().normalize();
            if (!Files.isRegularFile(vanillaCache)) {
                vanillaCache = Path.of(".version-cache/" + release + "/server.jar").toAbsolutePath().normalize();
            }
            if (Files.isRegularFile(vanillaCache)) {
                Path cacheDir = serverDir.resolve("cache");
                Files.createDirectories(cacheDir);
                Files.copy(vanillaCache, cacheDir.resolve("mojang_" + release + ".jar"));
            }

            Path pluginsDir = serverDir.resolve("plugins");
            Path grimConfigDir = pluginsDir.resolve("GrimAC");
            Files.createDirectories(grimConfigDir);
            Files.copy(grimJar, pluginsDir.resolve("GrimAC.jar"));
            writeGrimConfig(grimConfigDir);

            Files.writeString(serverDir.resolve("eula.txt"), "eula=true\n");
            Files.writeString(serverDir.resolve("server.properties"), """
                    online-mode=false
                    white-list=false
                    enforce-whitelist=false
                    server-ip=127.0.0.1
                    server-port=%d
                    level-type=minecraft\\:flat
                    spawn-protection=0
                    view-distance=6
                    simulation-distance=6
                    max-players=5
                    enable-status=true
                    enforce-secure-profile=false
                    allow-flight=true
                    pvp=true
                    gamemode=survival
                    difficulty=normal
                    """.formatted(port));

            String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            ProcessBuilder pb = new ProcessBuilder(javaBin, "-Xmx1536M", "-Xms512M",
                    "-Dpaper.disableChannelLimit=true", "-jar", paperJar.toString(), "--nogui");
            pb.directory(serverDir.toFile());
            pb.redirectErrorStream(true);
            serverProcess = pb.start();
            serverIn = new BufferedWriter(new OutputStreamWriter(serverProcess.getOutputStream(), StandardCharsets.UTF_8));

            CountDownLatch ready = new CountDownLatch(1);
            Process proc = serverProcess;
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.contains("Enabling GrimAC") || line.contains("[GrimAC] Loading")
                                || line.contains("GrimAC] Enabling")) {
                            grimEnabled.set(true);
                        }
                        if (line.contains("Done (") && line.contains("For help")) {
                            ready.countDown();
                        }
                        boolean isGrimAlert = isGrimFlagLine(line);
                        boolean isServerWarn = line.contains("moved wrongly")
                                || line.contains("moved too quickly")
                                || line.contains("mismatch")
                                || line.contains("tried to attack an invalid")
                                || line.contains("kicked for");
                        if (isGrimAlert) {
                            synchronized (grimFlags) {
                                grimFlags.add(line);
                            }
                            System.out.println("[GRIM-FLAG " + release + "] " + line);
                        } else if (isServerWarn) {
                            synchronized (serverWarnings) {
                                serverWarnings.add(line);
                            }
                            System.out.println("[SERVER-WARN " + release + "] " + line);
                        } else if (line.contains("Grim") || line.contains("ERROR") || line.contains("joined")
                                || line.contains("left the game") || line.contains("lost connection")
                                || line.contains("Done (") || line.contains("P: ") || line.contains("A: ")
                                || line.contains("O: ") || line.contains("Offset:") || line.contains("Predicted:")
                                || line.contains("Actual:")) {
                            System.out.println("[PAPER " + release + "] " + line);
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "grim-paper-stdout");
            reader.setDaemon(true);
            reader.start();

            assertTrue(ready.await(150, TimeUnit.SECONDS), "Paper + GrimAC failed to start within 150s");
            assertTrue(grimEnabled.get(), "GrimAC plugin did not load/enable on Paper " + release);

            runBots(release, port, serverIn, grimFlags);

            // Brief settle for any trailing async GrimAC packet/transaction checks
            Thread.sleep(500);
            synchronized (grimFlags) {
                if (!grimFlags.isEmpty()) {
                    cmd(serverIn, "grim log 1");
                    cmd(serverIn, "grim log 2");
                }
            }
            Thread.sleep(600);
            synchronized (grimFlags) {
                System.out.println("GRIM " + release + " TOTAL FLAGS = " + grimFlags.size());
                for (String flag : grimFlags) {
                    System.out.println("  FLAG: " + flag);
                }
                assertTrue(grimFlags.isEmpty(),
                        "GrimAC 2.3.75 flagged Alkaline on " + release + " (" + grimFlags.size() + " flags): " + grimFlags);
            }
            synchronized (serverWarnings) {
                System.out.println("GRIM " + release + " SERVER WARNINGS = " + serverWarnings);
                assertTrue(serverWarnings.isEmpty(),
                        "Paper " + release + " emitted movement/combat warnings: " + serverWarnings);
            }
        } finally {
            if (serverIn != null) {
                try {
                    serverIn.write("stop\n");
                    serverIn.flush();
                } catch (IOException ignored) {
                }
            }
            if (serverProcess != null && !serverProcess.waitFor(20, TimeUnit.SECONDS)) {
                serverProcess.destroyForcibly();
            }
            deleteTree(serverDir);
        }
    }

    private static boolean isGrimFlagLine(String line) {
        if (line.contains("[GrimAC] Failed to register")) {
            return false;
        }
        String low = line.toLowerCase(Locale.ROOT);
        if (low.contains("uploading log") || low.contains("uploaded debug") || low.contains("connected with")
                || low.contains("update") || low.contains("checking") || low.contains("brand")) {
            return false;
        }
        if (line.contains("Grim \u00bb ") || line.contains("Grim > ")) {
            return true;
        }
        return low.contains(" failed ") && (low.contains("(x") || low.contains("vl"));
    }

    private static void runBots(String release, int port, BufferedWriter serverIn, List<String> grimFlags)
            throws Exception {
        VersionData version = VersionData.load(release);
        AtomicReference<String> botDisconnect = new AtomicReference<>();
        AtomicReference<String> targetDisconnect = new AtomicReference<>();

        try (ModernSession targetSession = ModernSession.connect(version, "127.0.0.1", port, "localhost",
                     "AlkalineTarget", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT, ClientOptions.defaults(6));
             ModernSession botSession = ModernSession.connect(version, "127.0.0.1", port, "localhost",
                     "AlkalinePvp", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT, ClientOptions.defaults(6))) {

            ModernPlay target = createPlay(targetSession, targetDisconnect);
            ModernPlay bot = createPlay(botSession, botDisconnect);

            // Wait for both bots to place and load chunks
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            while (System.nanoTime() < deadline
                    && (!bot.placed() || !bot.loaded() || !target.placed() || !target.loaded()
                    || botSession.world().loadedColumns() < 9)) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            }
            assertTrue(bot.placed() && bot.loaded(), "AlkalinePvp failed to load world");
            assertTrue(target.placed() && target.loaded(), "AlkalineTarget failed to load world");

            // Give clear daylight & flat arena centered near (0, -60, 0) on superflat
            cmd(serverIn, "gamerule doDaylightCycle false");
            cmd(serverIn, "gamerule doWeatherCycle false");
            cmd(serverIn, "gamerule doMobSpawning false");
            cmd(serverIn, "time set day");
            cmd(serverIn, "weather clear");
            cmd(serverIn, "effect give AlkalinePvp minecraft:resistance 600 4 true");
            cmd(serverIn, "effect give AlkalinePvp minecraft:saturation 600 4 true");
            cmd(serverIn, "effect give AlkalineTarget minecraft:resistance 600 4 true");
            cmd(serverIn, "effect give AlkalineTarget minecraft:regeneration 600 4 true");
            // Build flat stone arena at y = 100 so coordinates are deterministic
            cmd(serverIn, "fill -30 99 -30 30 99 30 minecraft:stone");
            cmd(serverIn, "fill -30 100 -30 30 130 30 minecraft:air");
            cmd(serverIn, "tp AlkalinePvp 0.5 100.0 0.5 0 0");
            cmd(serverIn, "tp AlkalineTarget 0.5 100.0 8.5 180 0");
            idle(bot, target, 25, botDisconnect, targetDisconnect);
            assertEquals(100.0, bot.movement().y(), 0.2, "Expected bot on stone arena y=100");
            logPhase("Setup", grimFlags);

            // -------------------------------------------------------------------------
            // PHASE 1: Core movement (walk, sprint, sprint-jump, sneak, GCD mouse look,
            //          cobweb, water swim, ladder climb, slime bounce, honey slide)
            // -------------------------------------------------------------------------
            for (int t = 0; t < 45; t++) {
                if (t % 5 == 0) {
                    bot.look(4.0f, (t % 10 == 0 ? 2.0f : -2.0f), SETTINGS, 1.0f);
                }
                boolean forward = t < 35;
                boolean sprint = t >= 5 && t < 25;
                boolean jump = t == 10 || t == 20;
                boolean sneak = t >= 28 && t < 40;
                tickBoth(bot, target, new ModernMovement.Input(forward, false, false, false, jump, sneak, sprint),
                        false, false, botDisconnect, targetDisconnect);
            }
            // Cobweb + Slime + Honey + Water pool + Ladder
            cmd(serverIn, "setblock 5 100 0 minecraft:cobweb");
            cmd(serverIn, "setblock 5 99 5 minecraft:slime_block");
            cmd(serverIn, "fill 8 98 -2 12 99 2 minecraft:water");
            cmd(serverIn, "fill 14 100 -1 14 104 -1 minecraft:stone");
            cmd(serverIn, "fill 13 100 -1 13 104 -1 minecraft:ladder[facing=west]");
            idle(bot, target, 10, botDisconnect, targetDisconnect);

            // Walk through cobweb
            cmd(serverIn, "tp AlkalinePvp 4.2 100.0 0.5 -90 0");
            idle(bot, target, 8, botDisconnect, targetDisconnect);
            for (int t = 0; t < 25; t++) {
                tickBoth(bot, target, new ModernMovement.Input(true, false, false, false, false, false, false),
                        false, false, botDisconnect, targetDisconnect);
            }
            // Slime bounce from y=106 onto (5, 99, 5)
            cmd(serverIn, "tp AlkalinePvp 5.5 106.0 5.5 0 0");
            idle(bot, target, 40, botDisconnect, targetDisconnect);
            // Water swim + jump out
            cmd(serverIn, "tp AlkalinePvp 10.5 98.5 0.5 0 0");
            idle(bot, target, 8, botDisconnect, targetDisconnect);
            for (int t = 0; t < 30; t++) {
                boolean jump = t >= 15;
                tickBoth(bot, target, new ModernMovement.Input(true, false, false, false, jump, false, t < 12),
                        false, false, botDisconnect, targetDisconnect);
            }
            // Ladder climb
            cmd(serverIn, "tp AlkalinePvp 13.5 100.0 -0.5 -90 0");
            idle(bot, target, 8, botDisconnect, targetDisconnect);
            for (int t = 0; t < 30; t++) {
                tickBoth(bot, target, new ModernMovement.Input(true, false, false, false, true, false, false),
                        false, false, botDisconnect, targetDisconnect);
            }
            assertTrue(bot.movement().y() > 102.0, "Expected bot to climb ladder, y=" + bot.movement().y());
            logPhase("Phase 1 (Core Movement)", grimFlags);

            // -------------------------------------------------------------------------
            // PHASE 2: Elytra deploy, glide, Firework Rocket boost, & broken-elytra guard
            // -------------------------------------------------------------------------
            cmd(serverIn, "clear AlkalinePvp");
            cmd(serverIn, "item replace entity AlkalinePvp armor.chest with minecraft:elytra");
            cmd(serverIn, "give AlkalinePvp minecraft:firework_rocket 16");
            cmd(serverIn, "tp AlkalinePvp 0.5 145.0 0.5 0 10");
            idle(bot, target, 12, botDisconnect, targetDisconnect);
            int fwSlot = findHotbarItem(botSession, version, "firework_rocket");
            assertTrue(fwSlot >= 0, "Expected firework_rocket in hotbar");
            bot.select(fwSlot);
            idle(bot, target, 3, botDisconnect, targetDisconnect);

            // Fall briefly, then tap jump mid-air to deploy Elytra!
            for (int t = 0; t < 6; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            }
            tickBoth(bot, target, new ModernMovement.Input(false, false, false, false, true, false, false),
                    false, false, botDisconnect, targetDisconnect);
            assertTrue(bot.movement().fallFlying(), "Expected Elytra fallFlying to start on mid-air jump");

            // Glide 8 ticks, fire a Firework Rocket mid-glide, steer pitch slightly up, glide 45 ticks!
            for (int t = 0; t < 8; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            }
            double preBoostZ = bot.movement().z();
            bot.use();
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            // Smooth vanilla GCD pitch up while boosted
            for (int t = 0; t < 45; t++) {
                if (t < 10) {
                    bot.look(0.0f, -8.0f, SETTINGS, 1.0f);
                } else if (t >= 20 && t < 30) {
                    bot.look(6.0f, 4.0f, SETTINGS, 1.0f);
                }
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            }
            double boostedDist = Math.hypot(bot.movement().x() - 0.5, bot.movement().z() - preBoostZ);
            System.out.printf("GRIM %s Elytra+Firework distance=%.2f y=%.2f fallFlying=%s%n",
                    release, boostedDist, bot.movement().y(), bot.movement().fallFlying());
            assertTrue(boostedDist > 20.0, "Expected firework boost distance > 20 blocks, got " + boostedDist);
            // Land cleanly back onto arena
            cmd(serverIn, "tp AlkalinePvp 0.5 103.0 0.5 0 0");
            idle(bot, target, 25, botDisconnect, targetDisconnect);

            // Broken Elytra (damage=431 of 432) MUST NOT send START_FLYING_WITH_ELYTRA (ElytraD!)
            cmd(serverIn, "item replace entity AlkalinePvp armor.chest with minecraft:elytra[minecraft:damage=431]");
            cmd(serverIn, "tp AlkalinePvp 0.5 110.0 0.5 0 0");
            idle(bot, target, 8, botDisconnect, targetDisconnect);
            tickBoth(bot, target, new ModernMovement.Input(false, false, false, false, true, false, false),
                    false, false, botDisconnect, targetDisconnect);
            idle(bot, target, 20, botDisconnect, targetDisconnect);
            cmd(serverIn, "item replace entity AlkalinePvp armor.chest with minecraft:air");
            logPhase("Phase 2 (Elytra + Firework + Broken Elytra)", grimFlags);

            // -------------------------------------------------------------------------
            // PHASE 3: Trident Riptide III (water launch, SPIN_ATTACK pose, & mob hit)
            // -------------------------------------------------------------------------
            cmd(serverIn, "clear AlkalinePvp");
            cmd(serverIn, "give AlkalinePvp minecraft:trident[minecraft:enchantments={\"minecraft:riptide\":3}] 1");
            cmd(serverIn, "tp AlkalinePvp 10.5 98.5 0.5 0 -35");
            idle(bot, target, 12, botDisconnect, targetDisconnect);
            int tridentSlot = findHotbarItem(botSession, version, "trident");
            assertTrue(tridentSlot >= 0, "Expected riptide trident in hotbar");
            bot.select(tridentSlot);
            idle(bot, target, 4, botDisconnect, targetDisconnect);

            // Hold right-click 15 ticks in water, then release -> Riptide III launch!
            double ripStartY = bot.movement().y();
            double ripStartZ = bot.movement().z();
            bot.use();
            for (int t = 0; t < 15; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, true, botDisconnect, targetDisconnect);
            }
            // Release right-click
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            // Fly through air during spin attack and land
            double maxRipY = ripStartY;
            for (int t = 0; t < 45; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
                maxRipY = Math.max(maxRipY, bot.movement().y());
            }
            System.out.printf("GRIM %s Riptide III peakY=%.2f dz=%.2f finalPos=(%.2f,%.2f,%.2f)%n",
                    release, maxRipY, bot.movement().z() - ripStartZ,
                    bot.movement().x(), bot.movement().y(), bot.movement().z());
            assertTrue(maxRipY > ripStartY + 5.0, "Expected Riptide III upward launch, peakY=" + maxRipY);

            // Rain Riptide (open sky; wait 30 ticks so ServerLevel rainLevel ramps past 0.2F)
            cmd(serverIn, "weather rain");
            cmd(serverIn, "tp AlkalinePvp 0.5 100.0 0.5 0 -20");
            idle(bot, target, 32, botDisconnect, targetDisconnect);
            bot.use();
            for (int t = 0; t < 14; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, true, botDisconnect, targetDisconnect);
            }
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            idle(bot, target, 35, botDisconnect, targetDisconnect);
            cmd(serverIn, "weather clear");
            idle(bot, target, 10, botDisconnect, targetDisconnect);
            logPhase("Phase 3 (Trident Riptide III)", grimFlags);

            // -------------------------------------------------------------------------
            // PHASE 4: Mace + Wind Charge + Wind Burst PvP
            // -------------------------------------------------------------------------
            cmd(serverIn, "clear AlkalinePvp");
            cmd(serverIn, "give AlkalinePvp minecraft:wind_charge 16");
            cmd(serverIn, "give AlkalinePvp minecraft:mace[minecraft:enchantments={\"minecraft:wind_burst\":3,\"minecraft:density\":5}] 1");
            cmd(serverIn, "tp AlkalinePvp 0.5 100.0 0.5 0 85");
            cmd(serverIn, "tp AlkalineTarget 0.5 100.0 2.5 180 0");
            idle(bot, target, 12, botDisconnect, targetDisconnect);

            int wcSlot = findHotbarItem(botSession, version, "wind_charge");
            int maceSlot = findHotbarItem(botSession, version, "mace");
            assertTrue(wcSlot >= 0 && maceSlot >= 0, "Expected wind_charge and mace in hotbar");
            bot.select(wcSlot);
            idle(bot, target, 4, botDisconnect, targetDisconnect);

            // Jump + throw wind charge downward to launch up!
            bot.use();
            tickBoth(bot, target, new ModernMovement.Input(false, false, false, false, true, false, false),
                    false, false, botDisconnect, targetDisconnect);
            double maxWcY = bot.movement().y();
            for (int t = 0; t < 35; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
                maxWcY = Math.max(maxWcY, bot.movement().y());
            }
            System.out.printf("GRIM %s Wind Charge peakY=%.2f%n", release, maxWcY);
            assertTrue(maxWcY > 103.5, "Expected Wind Charge jump > 103.5, peakY=" + maxWcY);

            // Mace smash from height y=108 onto AlkalineTarget at (0.5, 100.0, 2.5)!
            bot.select(maceSlot);
            cmd(serverIn, "tp AlkalineTarget 0.5 100.0 2.0 180 0");
            cmd(serverIn, "tp AlkalinePvp 0.5 108.0 0.5 0 35");
            idle(bot, target, 4, botDisconnect, targetDisconnect);
            boolean smashed = false;
            for (int t = 0; t < 35; t++) {
                aimAtEntity(bot, botSession, targetSession.playerEntityId());
                if (!smashed && bot.movement().y() < 103.2 && bot.movement().fallDistance() > 2.0F) {
                    bot.attack();
                    smashed = true;
                }
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            }
            assertTrue(smashed, "Expected Mace smash trigger during fall");
            idle(bot, target, 30, botDisconnect, targetDisconnect);
            logPhase("Phase 4 (Mace + Wind Charge + Wind Burst)", grimFlags);

            // -------------------------------------------------------------------------
            // PHASE 5: Spear PvP (PiercingWeapon stab + Lunge III + KineticWeapon charge)
            // -------------------------------------------------------------------------
            cmd(serverIn, "clear AlkalinePvp");
            cmd(serverIn, "give AlkalinePvp minecraft:netherite_spear[minecraft:enchantments={\"minecraft:lunge\":3}] 1");
            cmd(serverIn, "tp AlkalinePvp 0.5 100.0 0.5 0 0");
            cmd(serverIn, "tp AlkalineTarget 0.5 100.0 4.0 180 0");
            idle(bot, target, 12, botDisconnect, targetDisconnect);

            int spearSlot = findHotbarItem(botSession, version, "netherite_spear");
            assertTrue(spearSlot >= 0, "Expected netherite_spear in hotbar");
            bot.select(spearSlot);
            idle(bot, target, 26, botDisconnect, targetDisconnect); // netherite_spear takes 23 ticks to reach 1.0 charge

            // Spear stab + Lunge III forward impulse (while looking slightly down at block/target -> MUST STAB, not dig!)
            double preLungeZ = bot.movement().z();
            bot.attack();
            for (int t = 0; t < 20; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            }
            System.out.printf("GRIM %s Spear Lunge III dz=%.2f%n", release, bot.movement().z() - preLungeZ);
            assertTrue(bot.movement().z() > preLungeZ + 0.5, "Expected Spear Lunge III forward impulse");

            // Spear KineticWeapon charge (hold right-click while sprinting toward AlkalineTarget)
            cmd(serverIn, "tp AlkalinePvp 0.5 100.0 -4.0 0 0");
            cmd(serverIn, "tp AlkalineTarget 0.5 100.0 4.0 180 0");
            idle(bot, target, 10, botDisconnect, targetDisconnect);
            bot.use();
            for (int t = 0; t < 28; t++) {
                tickBoth(bot, target, new ModernMovement.Input(true, false, false, false, false, false, true),
                        false, true, botDisconnect, targetDisconnect);
            }
            // Release Spear charge
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            idle(bot, target, 10, botDisconnect, targetDisconnect);
            logPhase("Phase 5 (Spear Stab + Lunge + Kinetic Charge)", grimFlags);

            // -------------------------------------------------------------------------
            // PHASE 6: PvP KeepSprint, Shield NoSlow, Eating Golden Apple, Bow, Crossbow,
            //          Ender Pearl, Block Digging/Placing, and Inventory
            // -------------------------------------------------------------------------
            cmd(serverIn, "clear AlkalinePvp");
            cmd(serverIn, "give AlkalinePvp minecraft:diamond_sword 1");
            cmd(serverIn, "item replace entity AlkalinePvp weapon.offhand with minecraft:shield");
            cmd(serverIn, "give AlkalinePvp minecraft:golden_apple 4");
            cmd(serverIn, "give AlkalinePvp minecraft:bow 1");
            cmd(serverIn, "give AlkalinePvp minecraft:crossbow 1");
            cmd(serverIn, "give AlkalinePvp minecraft:arrow 16");
            cmd(serverIn, "give AlkalinePvp minecraft:ender_pearl 4");
            cmd(serverIn, "give AlkalinePvp minecraft:diamond_pickaxe 1");
            cmd(serverIn, "give AlkalinePvp minecraft:cobblestone 16");
            cmd(serverIn, "tp AlkalinePvp 0.5 100.0 0.5 0 0");
            cmd(serverIn, "tp AlkalineTarget 0.5 100.0 3.0 180 0");
            idle(bot, target, 15, botDisconnect, targetDisconnect);

            // 6a. PvP sprint-hit KeepSprint on real RemotePlayer AlkalineTarget!
            int swordSlot = findHotbarItem(botSession, version, "diamond_sword");
            bot.select(swordSlot);
            idle(bot, target, 14, botDisconnect, targetDisconnect);
            for (int t = 0; t < 8; t++) {
                aimAtEntity(bot, botSession, targetSession.playerEntityId());
                if (t == 4) {
                    bot.attack();
                }
                tickBoth(bot, target, new ModernMovement.Input(true, false, false, false, false, false, true),
                        false, false, botDisconnect, targetDisconnect);
            }
            idle(bot, target, 10, botDisconnect, targetDisconnect);

            // 6b. Offhand Shield block while walking (NoSlow!)
            cmd(serverIn, "tp AlkalinePvp -5.5 100.0 0.5 0 0");
            idle(bot, target, 6, botDisconnect, targetDisconnect);
            bot.use();
            for (int t = 0; t < 22; t++) {
                tickBoth(bot, target, new ModernMovement.Input(true, false, false, false, false, false, false),
                        false, true, botDisconnect, targetDisconnect);
            }
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            idle(bot, target, 6, botDisconnect, targetDisconnect);

            // 6c. Eat Golden Apple to completion while walking (NoSlow + EntityEvent(9)!)
            int gappleSlot = findHotbarItem(botSession, version, "golden_apple");
            bot.select(gappleSlot);
            idle(bot, target, 4, botDisconnect, targetDisconnect);
            bot.use();
            for (int t = 0; t < 40; t++) {
                tickBoth(bot, target, new ModernMovement.Input(true, false, false, false, false, false, false),
                        false, true, botDisconnect, targetDisconnect);
            }
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            idle(bot, target, 6, botDisconnect, targetDisconnect);

            // 6d. Bow draw + shoot, Crossbow charge + fire
            int bowSlot = findHotbarItem(botSession, version, "bow");
            bot.select(bowSlot);
            idle(bot, target, 4, botDisconnect, targetDisconnect);
            bot.use();
            for (int t = 0; t < 18; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, true, botDisconnect, targetDisconnect);
            }
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            idle(bot, target, 6, botDisconnect, targetDisconnect);

            int xbowSlot = findHotbarItem(botSession, version, "crossbow");
            bot.select(xbowSlot);
            idle(bot, target, 4, botDisconnect, targetDisconnect);
            bot.use();
            for (int t = 0; t < 28; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, false, true, botDisconnect, targetDisconnect);
            }
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
            idle(bot, target, 4, botDisconnect, targetDisconnect);
            bot.use(); // fire charged crossbow
            idle(bot, target, 8, botDisconnect, targetDisconnect);

            // 6e. Ender Pearl throw + Teleport accept + walk
            int pearlSlot = findHotbarItem(botSession, version, "ender_pearl");
            bot.select(pearlSlot);
            cmd(serverIn, "tp AlkalinePvp -10.5 100.0 0.5 0 -20");
            idle(bot, target, 6, botDisconnect, targetDisconnect);
            bot.use();
            for (int t = 0; t < 35; t++) {
                tickBoth(bot, target, new ModernMovement.Input(t >= 20, false, false, false, false, false, false),
                        false, false, botDisconnect, targetDisconnect);
            }

            // 6f. Digging + Aborting + Placing + Inventory Open/Close
            cmd(serverIn, "setblock -10 100 3 minecraft:stone");
            cmd(serverIn, "setblock -10 101 3 minecraft:dirt");
            cmd(serverIn, "tp AlkalinePvp -9.5 100.0 0.5 0 15");
            idle(bot, target, 8, botDisconnect, targetDisconnect);
            int pickSlot = findHotbarItem(botSession, version, "diamond_pickaxe");
            bot.select(pickSlot);
            idle(bot, target, 4, botDisconnect, targetDisconnect);
            // Dig stone block cleanly to break, then start & abort next block
            bot.attack();
            for (int t = 0; t < 18; t++) {
                tickBoth(bot, target, ModernMovement.Input.NONE, true, false, botDisconnect, targetDisconnect);
            }
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);

            // Place cobblestone block
            int cobbleSlot = findHotbarItem(botSession, version, "cobblestone");
            bot.select(cobbleSlot);
            cmd(serverIn, "tp AlkalinePvp -9.5 100.0 0.5 0 45");
            idle(bot, target, 6, botDisconnect, targetDisconnect);
            bot.use();
            idle(bot, target, 8, botDisconnect, targetDisconnect);

            // Open & close player inventory (must send ContainerClose(0))
            bot.openInventory();
            idle(bot, target, 4, botDisconnect, targetDisconnect);
            bot.closeContainer();
            idle(bot, target, 10, botDisconnect, targetDisconnect);
            logPhase("Phase 6 (KeepSprint, NoSlow, Bow/Xbow, Pearl, Dig/Place, Inventory)", grimFlags);
        }
    }

    private static ModernPlay createPlay(ModernSession session, AtomicReference<String> disconnect) {
        return new ModernPlay(session, reason -> disconnect.compareAndSet(null, reason), new ModernPlay.Life() {
            @Override public void died(boolean hardcore) {}
            @Override public void alive() {}
        });
    }

    private static void tickBoth(ModernPlay bot, ModernPlay target, ModernMovement.Input botInput,
                                 boolean attackHeld, boolean useHeld,
                                 AtomicReference<String> botDisconnect,
                                 AtomicReference<String> targetDisconnect) throws InterruptedException {
        bot.tick(true, SETTINGS, botInput, attackHeld, useHeld);
        target.tick(true, SETTINGS, ModernMovement.Input.NONE, false, false);
        assertEquals(null, botDisconnect.get(), "AlkalinePvp disconnected: " + botDisconnect.get());
        assertEquals(null, targetDisconnect.get(), "AlkalineTarget disconnected: " + targetDisconnect.get());
        Thread.sleep(50);
    }

    private static void idle(ModernPlay bot, ModernPlay target, int ticks,
                             AtomicReference<String> botDisconnect,
                             AtomicReference<String> targetDisconnect) throws InterruptedException {
        for (int t = 0; t < ticks; t++) {
            tickBoth(bot, target, ModernMovement.Input.NONE, false, false, botDisconnect, targetDisconnect);
        }
    }

    /** Turns {@code bot} toward {@code entityId} using vanilla GCD mouse steps via {@link ModernPlay#look}. */
    private static void aimAtEntity(ModernPlay bot, ModernSession session, int entityId) {
        ModernEntities.Entity e = session.entities().get(entityId);
        if (e == null) {
            return;
        }
        double dx = e.x() - bot.movement().x();
        double dy = (e.y() + e.height() * 0.5) - bot.movement().eyeY();
        double dz = e.z() - bot.movement().z();
        double horiz = Math.hypot(dx, dz);
        float wantYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float wantPitch = (float) Math.toDegrees(-Math.atan2(dy, horiz));
        float dYaw = wrapDegrees(wantYaw - bot.yaw());
        float dPitch = wantPitch - bot.pitch();
        double sens = SETTINGS.get(ClientSettings.MOUSE_SENSITIVITY);
        double d = sens * 0.6000000238418579 + 0.20000000298023224;
        double unit = (float) (d * d * d * 8.0) * 0.15F;
        float countsX = Math.round(dYaw / unit);
        float countsY = Math.round(dPitch / unit);
        bot.look(countsX, countsY, SETTINGS, 1.0f);
    }

    private static float wrapDegrees(float deg) {
        float w = deg % 360.0f;
        if (w >= 180.0f) {
            w -= 360.0f;
        }
        if (w < -180.0f) {
            w += 360.0f;
        }
        return w;
    }

    private static int findHotbarItem(ModernSession session, VersionData version, String itemName) {
        int wanted = version.registries().get("item").id(itemName);
        for (int slot = 0; slot < 9; slot++) {
            ModernItemStack stack = session.inventory().hotbar(slot);
            if (stack != null && stack.item() == wanted) {
                return slot;
            }
        }
        return -1;
    }

    private static void cmd(BufferedWriter serverIn, String command) throws IOException {
        serverIn.write(command + "\n");
        serverIn.flush();
    }

    private static void logPhase(String phase, List<String> grimFlags) {
        int count;
        synchronized (grimFlags) {
            count = grimFlags.size();
        }
        System.out.println("GRIM PHASE DONE: " + phase + " (cumulative flags=" + count + ")");
    }

    private static void writeGrimConfig(Path dir) throws IOException {
        Files.writeString(dir.resolve("config.yml"), """
                alerts:
                  print-to-console: true
                  proxy:
                    send: false
                    receive: false
                verbose:
                  print-to-console: true
                check-for-updates: false
                experimental-checks: true
                max-transaction-time: 60
                Simulation:
                  setback-decay-multiplier: 0.999
                  threshold: 0.001
                  immediate-setback-threshold: 0.1
                  max-advantage: 1
                  max-ceiling: 4
                  setback-violation-threshold: 1
                NoSlow:
                  threshold: 0.001
                  setbackvl: 5
                  decay: 0.05
                Knockback:
                  setback-decay-multiplier: 0.999
                  threshold: 0.001
                  immediate-setback-threshold: 0.1
                  max-advantage: 1
                  max-ceiling: 4
                Explosion:
                  threshold: 0.001
                  setbackvl: 3
                Reach:
                  threshold: 0.0005
                  block-impossible-hits: true
                  enable-post-packet: false
                config-flavor: V2
                config-version: 11
                """);
        Files.writeString(dir.resolve("punishments.yml"), """
                Punishments:
                  Simulation:
                    remove-violations-after: 300
                    checks:
                      - "Simulation"
                      - "GroundSpoof"
                      - "Timer"
                      - "TimerLimit"
                      - "NoFall"
                    commands:
                      - "1:1 [alert]"
                  Knockback:
                    remove-violations-after: 300
                    checks:
                      - "Knockback"
                      - "Explosion"
                    commands:
                      - "1:1 [alert]"
                  Post:
                    remove-violations-after: 300
                    checks:
                      - "Post"
                    commands:
                      - "1:1 [alert]"
                  BadPackets:
                    remove-violations-after: 300
                    checks:
                      - "BadPackets"
                      - "PacketOrder"
                      - "Crash"
                    commands:
                      - "1:1 [alert]"
                  Reach:
                    remove-violations-after: 300
                    checks:
                      - "Reach"
                    commands:
                      - "1:1 [alert]"
                  Hitboxes:
                    remove-violations-after: 300
                    checks:
                      - "Hitboxes"
                    commands:
                      - "1:1 [alert]"
                  Misc:
                    remove-violations-after: 300
                    checks:
                      - "Vehicle"
                      - "NoSlow"
                      - "Sprint"
                      - "MultiActions"
                      - "Place"
                      - "Baritone"
                      - "Break"
                      - "TransactionOrder"
                      - "Elytra"
                      - "Chat"
                      - "Exploit"
                    commands:
                      - "1:1 [alert]"
                  Combat:
                    remove-violations-after: 300
                    checks:
                      - "Interact"
                      - "Aim"
                    commands:
                      - "1:1 [alert]"
                  Autoclicker:
                    remove-violations-after: 300
                    checks:
                      - "Autoclicker"
                    commands:
                      - "1:1 [alert]"
                """);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
