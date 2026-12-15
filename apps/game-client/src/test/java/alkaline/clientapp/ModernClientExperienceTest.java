package alkaline.clientapp;

import alkaline.audio.SoundCategory;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.protocol.modern.ModernCombat;
import alkaline.protocol.modern.ModernCooldowns;
import alkaline.protocol.modern.ModernItemStack;
import alkaline.protocol.modern.ModernSession;
import alkaline.renderer.asset.ZipAssetSource;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.world.ModernBlockPalette;
import alkaline.ui.hud.HudItem;
import alkaline.ui.hud.HudSprites;
import alkaline.version.VersionData;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModernClientExperienceTest {
    @Test
    void mapsAllModernSoundSourcesToAudioCategories() {
        assertEquals(SoundCategory.MASTER, ModernSounds.category(0));
        assertEquals(SoundCategory.MUSIC, ModernSounds.category(1));
        assertEquals(SoundCategory.RECORDS, ModernSounds.category(2));
        assertEquals(SoundCategory.WEATHER, ModernSounds.category(3));
        assertEquals(SoundCategory.BLOCKS, ModernSounds.category(4));
        assertEquals(SoundCategory.HOSTILE, ModernSounds.category(5));
        assertEquals(SoundCategory.NEUTRAL, ModernSounds.category(6));
        assertEquals(SoundCategory.PLAYERS, ModernSounds.category(7));
        assertEquals(SoundCategory.AMBIENT, ModernSounds.category(8));
        assertEquals(SoundCategory.PLAYERS, ModernSounds.category(9)); // VOICE
        assertEquals(SoundCategory.MASTER, ModernSounds.category(10)); // UI
    }

    @Test
    void combatUsesPatchedConsumableDurationAndAnimation() {
        VersionData version = VersionData.load("26.4");
        ModernCombat combat = new ModernCombat(version);
        ModernCooldowns cooldowns = new ModernCooldowns();
        int appleId = version.registries().get("item").id("apple");
        // Patched consumable: 2.0 seconds (40 ticks), drink animation (ordinal 2).
        ModernItemStack customDrink = new ModernItemStack(appleId, 1,
                new ModernItemStack.Patch(Map.of("consumable", List.of(2.0f, 2, "entity.generic.drink", true, List.of())),
                        Set.of()));
        assertTrue(combat.hasContinuousUse(customDrink));
        assertTrue(combat.startUsingItem(ModernSession.HAND_OFF, customDrink, cooldowns));
        assertEquals(40, combat.useDuration());
        assertEquals("drink", combat.useAnimation());
        assertEquals(ModernSession.HAND_OFF, combat.useHand());
    }

    @Test
    void modernCatalogParticlesAndBlockDebrisWorkAgainst263And264Jars() throws Exception {
        for (String release : new String[]{"26.3", "26.4"}) {
            Path jar = Path.of(".version-cache", release, "client.jar");
            if (!Files.isRegularFile(jar)) {
                jar = Path.of("..", "..", ".version-cache", release, "client.jar");
            }
            if (!Files.isRegularFile(jar)) {
                continue;
            }
            VersionData version = VersionData.load(release);
            try (ZipAssetSource assets = new ZipAssetSource(jar)) {
                RgbaImage particleAtlas = ModernParticleAtlas.buildParticleSheet(assets);
                assertNotNull(particleAtlas, release + " particle atlas should stitch");
                assertEquals(256, particleAtlas.width());
                assertEquals(256, particleAtlas.height());

                RgbaImage explosionAtlas = ModernParticleAtlas.buildExplosionSheet(assets);
                assertNotNull(explosionAtlas, release + " explosion atlas should stitch");
                assertEquals(128, explosionAtlas.width());
                assertEquals(128, explosionAtlas.height());

                HudSprites sprites = new HudSprites(assets);
                ModernItemCatalog catalog = new ModernItemCatalog(version, assets, sprites);
                var itemReg = version.registries().get("item");
                for (String name : new String[]{"diamond_sword", "oak_stairs", "leather_chestplate",
                        "potion", "grass_block", "shield", "chest", "creeper_spawn_egg"}) {
                    int id = itemReg.id(name);
                    assertTrue(id >= 0, release + " missing item " + name);
                    ModernItemStack stack = new ModernItemStack(id, 1, ModernItemStack.Patch.EMPTY);
                    HudItem hud = catalog.hudItem(stack);
                    assertNotNull(hud, release + " hudItem null for " + name);
                    assertNotNull(hud.getIcon(), release + " icon null for " + name);
                    RgbaImage img = catalog.iconImage(hud.getIcon());
                    assertNotNull(img, release + " iconImage null for " + name + " (" + hud.getIcon() + ")");
                    assertTrue(img.width() > 0 && img.height() > 0);
                }

                // Verify dyed leather produces a unique tinted generated icon key.
                int leatherId = itemReg.id("leather_helmet");
                ModernItemStack dyed = new ModernItemStack(leatherId, 1,
                        new ModernItemStack.Patch(Map.of("dyed_color", 0xFF00AA), Set.of()));
                HudItem dyedHud = catalog.hudItem(dyed);
                assertNotNull(dyedHud);
                assertTrue(dyedHud.getIcon().startsWith("gen:m:leather_helmet:ff00aa"));

                // Verify ModernBlockPalette particleLayer and bounds on stone.
                ModernBlockPalette palette = ModernBlockPalette.load(assets, version);
                int stoneState = version.blocks().defaultState(version.registries().get("block").id("stone"));
                assertTrue(palette.particleLayer(stoneState) >= 0, release + " stone particle layer");
                float[] bounds = new float[6];
                palette.bounds(stoneState, bounds);
                assertEquals(0f, bounds[0]);
                assertEquals(1f, bounds[3]);

                if ("26.4".equals(release)) {
                    for (String name : new String[]{"ice_ball", "brittle_ice", "icicle", "ice_crystal",
                            "frostbite_spawn_egg", "music_disc_flurry", "calcite_pillar",
                            "packed_ice_bricks", "snow_bricks"}) {
                        int id = itemReg.id(name);
                        assertTrue(id >= 0, "26.4 missing item " + name);
                        HudItem hud = catalog.hudItem(new ModernItemStack(id, 1, ModernItemStack.Patch.EMPTY));
                        assertNotNull(hud, "26.4 hudItem null for " + name);
                        assertNotNull(hud.getIcon(), "26.4 icon null for " + name);
                        RgbaImage img = catalog.iconImage(hud.getIcon());
                        assertNotNull(img, "26.4 iconImage null for " + name);
                        assertTrue(img.width() > 0 && img.height() > 0);
                    }
                    int brittleState = version.blocks().defaultState(version.registries().get("block").id("brittle_ice"));
                    int icicleState = version.blocks().defaultState(version.registries().get("block").id("icicle"));
                    assertTrue(palette.hasModel(brittleState), "26.4 brittle_ice model");
                    assertTrue(palette.hasModel(icicleState), "26.4 icicle model");
                    assertEquals(alkaline.renderer.world.MaterialPass.TRANSLUCENT,
                            palette.texturePass(palette.particleLayer(brittleState)));
                }
            }
        }
    }

    @Test
    void versionAssetsDownloadsVerifiesSha1AndReusesCache(@org.junit.jupiter.api.io.TempDir Path tempDir)
            throws Exception {
        byte[] jarBytes = "PK\003\004mock-client-jar".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String sha1 = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-1").digest(jarBytes));
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        int[] hits = {0};
        server.createContext("/client.jar", exchange -> {
            hits[0]++;
            exchange.sendResponseHeaders(200, jarBytes.length);
            exchange.getResponseBody().write(jarBytes);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/client.jar";
            Path target = tempDir.resolve("versions").resolve("26.4").resolve("26.4.jar");
            int[] lastPct = {-1};
            VersionAssets.downloadArtifact(new VersionData.Artifact(url, sha1, jarBytes.length),
                    target, pct -> lastPct[0] = pct, () -> false);
            assertEquals(1, hits[0]);
            assertEquals(100, lastPct[0]);
            assertTrue(Files.isRegularFile(target));

            // Second call reuses the verified file without re-downloading.
            VersionAssets.downloadArtifact(new VersionData.Artifact(url, sha1, jarBytes.length),
                    target, null, () -> false);
            assertEquals(1, hits[0]);

            // Bad SHA-1 must fail and not leave a corrupt file behind.
            Path badTarget = tempDir.resolve("versions").resolve("26.4").resolve("bad.jar");
            assertThrows(java.io.IOException.class, () -> VersionAssets.downloadArtifact(
                    new VersionData.Artifact(url, "0000000000000000000000000000000000000000", jarBytes.length),
                    badTarget, null, () -> false));
            assertTrue(!Files.exists(badTarget));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void modernScoreboardBelowNameFormatsScore() {
        var board = new alkaline.protocol.modern.ModernScoreboard();
        NbtCompound title = new NbtCompound();
        title.putString("text", "HP");
        board.apply(new ModernSession.Objective("hp", 0, title, false, null));
        board.apply(new ModernSession.DisplayObjective(2, "hp"));
        board.apply(new ModernSession.Score("Steve", "hp", 18, null, null));
        assertEquals("18", ModernPlay.legacy(board.belowNameScore("Steve")));
    }
}
