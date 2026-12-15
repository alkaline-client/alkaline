package alkaline.clientapp;

import alkaline.protocol.modern.ModernEffects;
import alkaline.protocol.modern.ModernEntities;
import alkaline.protocol.modern.ModernSession;
import alkaline.renderer.asset.AssetSource;
import alkaline.renderer.image.ImageDecoder;
import alkaline.renderer.image.RgbaImage;
import alkaline.renderer.particle.ParticleEffects;
import alkaline.renderer.particle.ParticleSystem;
import alkaline.renderer.particle.VanillaParticles;
import java.io.IOException;
import java.io.InputStream;
import java.util.SplittableRandom;

/**
 * Builds 16x16 particle and 4x4 explosion sprite sheets from 26.3+ individual {@code textures/particle/*.png} files
 * (matching {@link VanillaParticles} cell positions) and translates modern particle / level / explosion events into
 * {@link ParticleEffects} and {@link ParticleSystem} spawns.
 */
final class ModernParticleAtlas {
    private static final int GRID = 16;
    private static final int CELL = 16;
    private static final int ATLAS_SIZE = GRID * CELL;
    private static final int EXP_GRID = 4;
    private static final int EXP_CELL = 32;
    private static final int EXP_SIZE = EXP_GRID * EXP_CELL;

    private ModernParticleAtlas() {
    }

    /** Stitches individual 26.x particle PNGs into a 256x256 atlas compatible with {@link VanillaParticles}. */
    static RgbaImage buildParticleSheet(AssetSource assets) {
        if (assets == null) {
            return null;
        }
        byte[] pixels = new byte[ATLAS_SIZE * ATLAS_SIZE * 4];
        boolean any = false;
        for (int i = 0; i < 8; i++) {
            any |= blitCell(assets, "generic_" + i, i, pixels, GRID, CELL);
            any |= blitCell(assets, "effect_" + i, 128 + i, pixels, GRID, CELL);
            any |= blitCell(assets, "spell_" + i, 144 + i, pixels, GRID, CELL);
            any |= blitCell(assets, "spark_" + i, 160 + i, pixels, GRID, CELL);
        }
        for (int i = 0; i < 4; i++) {
            any |= blitCell(assets, "splash_" + i, 19 + i, pixels, GRID, CELL);
        }
        any |= blitCell(assets, "bubble", 32, pixels, GRID, CELL);
        any |= blitCell(assets, "flame", 48, pixels, GRID, CELL);
        any |= blitCell(assets, "lava", 49, pixels, GRID, CELL);
        any |= blitCell(assets, "note", 64, pixels, GRID, CELL);
        any |= blitCell(assets, "critical_hit", 65, pixels, GRID, CELL);
        any |= blitCell(assets, "glint", 66, pixels, GRID, CELL);
        any |= blitCell(assets, "heart", 80, pixels, GRID, CELL);
        any |= blitCell(assets, "angry", 81, pixels, GRID, CELL);
        any |= blitCell(assets, "glint", 82, pixels, GRID, CELL);
        any |= blitCell(assets, "drip_fall", 113, pixels, GRID, CELL);
        for (int i = 0; i < 26; i++) {
            any |= blitCell(assets, "sga_" + (char) ('a' + i), 225 + i, pixels, GRID, CELL);
        }
        return any ? new RgbaImage(ATLAS_SIZE, ATLAS_SIZE, pixels) : null;
    }

    /** Stitches {@code explosion_0..15.png} into a 128x128 4x4 grid sheet. */
    static RgbaImage buildExplosionSheet(AssetSource assets) {
        if (assets == null) {
            return null;
        }
        byte[] pixels = new byte[EXP_SIZE * EXP_SIZE * 4];
        boolean any = false;
        for (int i = 0; i < 16; i++) {
            any |= blitCell(assets, "explosion_" + i, i, pixels, EXP_GRID, EXP_CELL);
        }
        return any ? new RgbaImage(EXP_SIZE, EXP_SIZE, pixels) : null;
    }

    private static boolean blitCell(AssetSource assets, String name, int cell, byte[] dst, int grid, int cellSize) {
        try (InputStream in = assets.open("assets/minecraft/textures/particle/" + name + ".png")) {
            if (in == null) {
                return false;
            }
            RgbaImage src = ImageDecoder.decode(in);
            int sw = src.width();
            int sh = src.height();
            byte[] sp = src.copyPixels();
            int cx = (cell % grid) * cellSize;
            int cy = (cell / grid) * cellSize;
            int atlasWidth = grid * cellSize;
            for (int y = 0; y < cellSize; y++) {
                int sy = Math.min(sh - 1, (y * sh) / cellSize);
                for (int x = 0; x < cellSize; x++) {
                    int sx = Math.min(sw - 1, (x * sw) / cellSize);
                    int sIdx = (sy * sw + sx) * 4;
                    int dIdx = ((cy + y) * atlasWidth + (cx + x)) * 4;
                    dst[dIdx] = sp[sIdx];
                    dst[dIdx + 1] = sp[sIdx + 1];
                    dst[dIdx + 2] = sp[sIdx + 2];
                    dst[dIdx + 3] = sp[sIdx + 3];
                }
            }
            return true;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    /** Dispatches a modern server event (particles, level event, explosion, crit animate) to {@code effects}. */
    static void handleEvent(ModernSession.Event event, ModernPlay play, ParticleEffects effects,
                            ParticleSystem system) {
        switch (event) {
            case ModernSession.Particles p -> spawnModernParticle(p, effects, system);
            case ModernSession.LevelEvent l -> handleLevelEvent(l, effects, system);
            case ModernSession.Exploded e -> {
                if (e.radius() >= 2.0f) {
                    effects.spawn(2, true, e.x(), e.y(), e.z(), 0, 0, 0);
                } else {
                    effects.spawn(1, true, e.x(), e.y(), e.z(), 0, 0, 0);
                }
            }
            case ModernSession.Animate a -> {
                if (a.action() == 4 || a.action() == 5) {
                    ModernEntities.Entity target = play.session().entities().get(a.entityId());
                    if (target != null) {
                        effects.critical(target.x(), target.y(), target.z(),
                                (float) target.width(), (float) target.height(), a.action() == 5);
                    }
                }
            }
            default -> {
            }
        }
    }

    private static void handleLevelEvent(ModernSession.LevelEvent l, ParticleEffects effects, ParticleSystem system) {
        switch (l.type()) {
            case 2000 -> effects.worldEffect(2000, l.x(), l.y(), l.z(), l.data());
            case 2001, 2014 -> effects.blockDestroyed(l.x(), l.y(), l.z(), l.data());
            case 2002, 2007 -> spawnPotionSplash(l.x() + 0.5, l.y() + 0.3, l.z() + 0.5, l.data(), system);
            case 2003 -> effects.worldEffect(2003, l.x(), l.y(), l.z(), l.data());
            case 2004 -> effects.worldEffect(2004, l.x(), l.y(), l.z(), l.data());
            case 1505 -> effects.worldEffect(2005, l.x(), l.y(), l.z(), l.data());
            default -> {
            }
        }
    }

    private static void spawnPotionSplash(double x, double y, double z, int rgb, ParticleSystem system) {
        SplittableRandom rnd = system.random();
        float r = ((rgb >> 16) & 0xFF) / 255f;
        float g = ((rgb >> 8) & 0xFF) / 255f;
        float b = (rgb & 0xFF) / 255f;
        for (int i = 0; i < 80; i++) {
            double reach = rnd.nextDouble() * 4.0;
            double angle = rnd.nextDouble() * Math.PI * 2.0;
            double vx = Math.cos(angle) * reach;
            double vz = Math.sin(angle) * reach;
            float shade = 0.75f + (float) rnd.nextDouble() * 0.25f;
            system.spawn(VanillaParticles.POTION_SPLASH, x + vx * 0.1, y, z + vz * 0.1,
                    vx * 0.05, (0.01 + rnd.nextDouble() * 0.5) * 0.2, vz * 0.05,
                    VanillaParticles.argb(r * shade, g * shade, b * shade, 1f), 0);
        }
    }

    private static void spawnModernParticle(ModernSession.Particles p, ParticleEffects effects, ParticleSystem system) {
        String name = p.particle();
        if (name == null) {
            return;
        }
        int colon = name.indexOf(':');
        if (colon >= 0) {
            name = name.substring(colon + 1);
        }
        // Colored dust & entity_effect options carry explicit ARGB/RGB in modern packets.
        if (p.options() instanceof ModernEffects.Dust dust) {
            int argb = 0xFF000000 | (dust.rgb() & 0xFFFFFF);
            spawnColored(VanillaParticles.REDSTONE, p, argb, system);
            return;
        }
        if (p.options() instanceof ModernEffects.DustTransition dust) {
            int argb = 0xFF000000 | (dust.fromRgb() & 0xFFFFFF);
            spawnColored(VanillaParticles.REDSTONE, p, argb, system);
            return;
        }
        if (p.options() instanceof ModernEffects.Color tinted) {
            spawnColored(VanillaParticles.MOB_SPELL, p, tinted.argb(), system);
            return;
        }
        if (p.options() instanceof ModernEffects.Spell spell) {
            spawnColored(VanillaParticles.MOB_SPELL, p, 0xFF000000 | (spell.rgb() & 0xFFFFFF), system);
            return;
        }
        if (p.options() instanceof ModernEffects.BlockState blockOpt) {
            int[] args = {blockOpt.state()};
            float speed = Math.max(Math.abs(p.speedX()), Math.max(Math.abs(p.speedY()), Math.abs(p.speedZ())));
            effects.packet(37, p.overrideLimiter(), p.x(), p.y(), p.z(),
                    p.spreadX(), p.spreadY(), p.spreadZ(), speed, p.count(), args);
            return;
        }
        if ("freezing".equals(name) || "snowflake".equals(name)) {
            spawnColored(VanillaParticles.SNOW_SHOVEL, p, 0xFFCCF2FF, system);
            return;
        }
        if ("soul_fire_flame".equals(name)) {
            spawnColored(VanillaParticles.FLAME, p, 0xFF33E6FF, system);
            return;
        }
        int legacyId = legacyParticleId(name);
        if (legacyId >= 0) {
            float speed = Math.max(Math.abs(p.speedX()), Math.max(Math.abs(p.speedY()), Math.abs(p.speedZ())));
            effects.packet(legacyId, p.overrideLimiter(), p.x(), p.y(), p.z(),
                    p.spreadX(), p.spreadY(), p.spreadZ(), speed, p.count(), new int[0]);
        }
    }

    private static void spawnColored(alkaline.renderer.particle.ParticleType type, ModernSession.Particles p,
                                     int argb, ParticleSystem system) {
        SplittableRandom rnd = system.random();
        int count = Math.min(Math.max(1, p.count()), 256);
        for (int i = 0; i < count; i++) {
            double px = p.count() == 0 ? p.x() : p.x() + rnd.nextGaussian() * p.spreadX();
            double py = p.count() == 0 ? p.y() : p.y() + rnd.nextGaussian() * p.spreadY();
            double pz = p.count() == 0 ? p.z() : p.z() + rnd.nextGaussian() * p.spreadZ();
            double vx = p.count() == 0 ? p.speedX() : rnd.nextGaussian() * p.speedX();
            double vy = p.count() == 0 ? p.speedY() : rnd.nextGaussian() * p.speedY();
            double vz = p.count() == 0 ? p.speedZ() : rnd.nextGaussian() * p.speedZ();
            system.spawn(type, px, py, pz, vx, vy, vz, argb, 0);
        }
    }

    private static int legacyParticleId(String name) {
        return switch (name) {
            case "poof", "gust", "small_gust" -> 0;
            case "explosion", "gust_emitter_small" -> 1;
            case "explosion_emitter", "gust_emitter_large", "sonic_boom" -> 2;
            case "firework" -> 3;
            case "bubble", "bubble_pop", "bubble_column_up", "current_down" -> 4;
            case "splash" -> 5;
            case "fishing" -> 6;
            case "underwater" -> 7;
            case "crit", "sweep_attack" -> 9;
            case "enchanted_hit" -> 10;
            case "smoke", "campfire_cosy_smoke", "white_smoke" -> 11;
            case "large_smoke", "campfire_signal_smoke" -> 12;
            case "effect" -> 13;
            case "instant_effect" -> 14;
            case "witch", "dragon_breath" -> 17;
            case "dripping_water", "falling_water", "landing_water" -> 18;
            case "dripping_lava", "falling_lava", "landing_lava" -> 19;
            case "angry_villager" -> 20;
            case "happy_villager", "composter", "wax_on", "wax_off", "scrape" -> 21;
            case "mycelium" -> 22;
            case "note" -> 23;
            case "portal", "reverse_portal" -> 24;
            case "enchant" -> 25;
            case "flame", "small_flame", "copper_fire_flame" -> 26;
            case "lava" -> 27;
            case "cloud", "sneeze" -> 29;
            case "item_snowball", "spit" -> 31;
            case "item_slime" -> 33;
            case "heart" -> 34;
            case "rain" -> 39;
            default -> -1;
        };
    }
}
