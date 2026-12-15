package alkaline.clientapp;

import alkaline.audio.AudioEngine;
import alkaline.audio.SoundCategory;
import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtNumber;
import alkaline.game.data.nbt.NbtString;
import alkaline.protocol.modern.ModernCombat;
import alkaline.protocol.modern.ModernEntities;
import alkaline.protocol.modern.ModernMovement;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.ModernWorld;
import alkaline.protocol.modern.ServerRegistries;
import alkaline.version.BlockTable;
import alkaline.version.StateTable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Sound playback for 26.3 and 26.4 sessions: maps modern {@code SoundSource} ordinals and attenuation ranges to
 * {@link AudioEngine}, handles {@code LevelEvent}, {@code GameEvent}, {@code StopSound} and explosions, and plays
 * local client-side footsteps, swimming, falling, eating/drinking and digging sounds from {@link StateTable#soundType}
 * (26.3) or synced {@code block_sound_set} registry data (26.4).
 */
final class ModernSounds {
    private static final StateTable.SoundType DEFAULT_SOUND = new StateTable.SoundType(
            "block.stone.break", "block.stone.step", "block.stone.place", "block.stone.hit", "block.stone.fall",
            1.0F, 1.0F);

    private final AudioEngine audio;
    private final BlockTable blocks;
    private final StateTable states;
    private final ServerRegistries registries;
    private final int jumpBoostEffectId;
    private final int snowBlockId;
    private final int hayBlockId;
    private final int slimeBlockId;
    private final Random random = new Random();
    private final Map<String, StateTable.SoundType> soundSetCache = new HashMap<>();
    private String dimension = "";

    ModernSounds(AudioEngine audio, ModernSession session) {
        this.audio = audio;
        this.blocks = session.version().blocks();
        this.states = blocks.states();
        this.registries = session.registries();
        this.jumpBoostEffectId = session.version().registries().get("mob_effect").id("jump_boost");
        var blockReg = session.version().registries().get("block");
        this.snowBlockId = blockReg.id("snow");
        this.hayBlockId = blockReg.id("hay_block");
        this.slimeBlockId = blockReg.id("slime_block");
    }

    /** Maps 26.x {@code SoundSource} ordinal (0..10) to Alkaline's mixer category. */
    static SoundCategory category(int source) {
        return switch (source) {
            case 0, 10 -> SoundCategory.MASTER; // MASTER, UI
            case 1 -> SoundCategory.MUSIC;
            case 2 -> SoundCategory.RECORDS;
            case 3 -> SoundCategory.WEATHER;
            case 4 -> SoundCategory.BLOCKS;
            case 5 -> SoundCategory.HOSTILE;
            case 6 -> SoundCategory.NEUTRAL;
            case 7, 9 -> SoundCategory.PLAYERS; // PLAYERS, VOICE
            case 8 -> SoundCategory.AMBIENT;
            default -> SoundCategory.MASTER;
        };
    }

    /** Handles server audio events (sound packets, explosions, stop-sound, game events, level events). */
    void event(ModernSession.Event event, ModernPlay play) {
        if (audio == null) {
            return;
        }
        switch (event) {
            case ModernSession.JoinGame join -> {
                dimension = join.dimension();
                soundSetCache.clear();
                audio.stopAll();
            }
            case ModernSession.Respawn respawn -> {
                if (!respawn.dimension().equals(dimension)) {
                    dimension = respawn.dimension();
                    audio.stopAll();
                }
            }
            case ModernSession.Reconfigured ignored -> {
                dimension = "";
                soundSetCache.clear();
                audio.stopAll();
            }
            case ModernSession.Sound sound -> {
                if (sound.sound() != null) {
                    audio.play(sound.sound(), category(sound.source()), sound.x(), sound.y(), sound.z(),
                            sound.volume(), sound.pitch(), sound.range());
                }
            }
            case ModernSession.EntitySound sound -> {
                if (sound.sound() != null) {
                    ModernEntities.Entity entity = play.session().entities().get(sound.entityId());
                    double sx = entity != null ? entity.x() : play.movement().x();
                    double sy = entity != null ? entity.y() : play.movement().y();
                    double sz = entity != null ? entity.z() : play.movement().z();
                    audio.play(sound.sound(), category(sound.source()), sx, sy, sz,
                            sound.volume(), sound.pitch(), sound.range());
                }
            }
            case ModernSession.Exploded exploded -> {
                if (exploded.playSound() && exploded.sound() != null) {
                    float pitch = (1.0F + (random.nextFloat() - random.nextFloat()) * 0.2F) * 0.7F;
                    audio.play(exploded.sound(), SoundCategory.BLOCKS, exploded.x(), exploded.y(), exploded.z(),
                            4.0F, pitch, exploded.soundRange());
                }
            }
            case ModernSession.StopSound stop -> {
                SoundCategory cat = stop.source() >= 0 ? category(stop.source()) : null;
                audio.stop(cat, stop.sound());
            }
            case ModernSession.GameEvent game -> {
                ModernMovement movement = play.movement();
                if (game.type() == 6) {
                    audio.play("entity.arrow.hit_player", SoundCategory.PLAYERS,
                            movement.x(), movement.eyeY(), movement.z(), 0.18F, 0.45F, 0.0F);
                } else if (game.type() == 10 && game.value() == 0.0F) {
                    audio.play("entity.elder_guardian.curse", SoundCategory.HOSTILE,
                            movement.x(), movement.y(), movement.z(), 1.0F, 1.0F, 0.0F);
                }
            }
            case ModernSession.LevelEvent level -> {
                if (level.global()) {
                    broadcast(level, play.movement());
                } else {
                    levelEvent(level.type(), level.x(), level.y(), level.z(), level.data());
                }
            }
            default -> {
            }
        }
    }

    /** Plays local client-side movement, item use and digging sounds once per 20 Hz tick. */
    void tick(ModernPlay play) {
        if (audio == null) {
            return;
        }
        ModernMovement movement = play.movement();
        ModernWorld world = play.session().world();
        if (movement.consumeStepped()) {
            step(movement, world);
        }
        float landedFall = movement.consumeLandedFall();
        if (landedFall > 0.0F) {
            fall(movement, world, landedFall, play.effectAmplifier(jumpBoostEffectId));
        }
        ModernCombat combat = play.combat();
        if (combat.isUsingItem()) {
            int ticks = combat.useTicks();
            if (ticks >= 7 && ticks % 4 == 0) {
                String anim = combat.useAnimation();
                if ("drink".equals(anim)) {
                    self(movement, "entity.generic.drink", 0.5F, random.nextFloat() * 0.1F + 0.9F);
                } else if ("eat".equals(anim)) {
                    self(movement, "entity.generic.eat", 0.5F + 0.5F * random.nextInt(2),
                            (random.nextFloat() - random.nextFloat()) * 0.2F + 1.0F);
                }
            }
        }
    }

    /** Local block break sound (also triggered on creative instant-break or digging completion). */
    void blockBroken(int x, int y, int z, int state) {
        if (audio == null || state <= 0) {
            return;
        }
        StateTable.SoundType sound = soundType(state);
        if (sound != null && sound.breakSound() != null && !sound.breakSound().isEmpty()) {
            audio.play(sound.breakSound(), SoundCategory.BLOCKS, x + 0.5, y + 0.5, z + 0.5,
                    (sound.volume() + 1.0F) / 2.0F, sound.pitch() * 0.8F, 0.0F);
        }
    }

    /** Local block hit sound every fourth digging tick. */
    void blockHit(int x, int y, int z, int state) {
        if (audio == null || state <= 0) {
            return;
        }
        StateTable.SoundType sound = soundType(state);
        if (sound != null && sound.hit() != null && !sound.hit().isEmpty()) {
            audio.play(sound.hit(), SoundCategory.BLOCKS, x + 0.5, y + 0.5, z + 0.5,
                    (sound.volume() + 1.0F) / 8.0F, sound.pitch() * 0.5F, 0.0F);
        }
    }

    private void step(ModernMovement movement, ModernWorld world) {
        if (movement.inWater()) {
            float volume = Math.min(1.0F, (float) Math.sqrt(
                    movement.motionX() * movement.motionX() * 0.2
                            + movement.motionY() * movement.motionY()
                            + movement.motionZ() * movement.motionZ() * 0.2) * 0.35F);
            self(movement, "entity.player.swim", volume, 1.0F + (random.nextFloat() - random.nextFloat()) * 0.4F);
            return;
        }
        int x = (int) Math.floor(movement.x());
        int y = (int) Math.floor(movement.y() - 0.2);
        int z = (int) Math.floor(movement.z());
        int state = world.state(x, y, z);
        if (state == 0 || states.has(state, StateTable.StateFlag.AIR)) {
            int below = world.state(x, y - 1, z);
            if (below > 0 && fenceLike(blocks.blockOfState(below))) {
                state = below;
                y--;
            }
        }
        int above = world.state(x, y + 1, z);
        if (snowBlockId >= 0 && above > 0 && blocks.blockOfState(above) == snowBlockId) {
            StateTable.SoundType snow = soundType(above);
            if (snow != null && snow.step() != null) {
                self(movement, snow.step(), snow.volume() * 0.15F, snow.pitch());
            }
            return;
        }
        if (state > 0 && !states.has(state, StateTable.StateFlag.LIQUID)) {
            StateTable.SoundType sound = soundType(state);
            if (sound != null && sound.step() != null && !sound.step().isEmpty()) {
                self(movement, sound.step(), sound.volume() * 0.15F, sound.pitch());
            }
        }
    }

    private void fall(ModernMovement movement, ModernWorld world, float distance, int jumpBoost) {
        if (movement.mayFly()) {
            return;
        }
        int x = (int) Math.floor(movement.x());
        int y = (int) Math.floor(movement.y() - 0.2);
        int z = (int) Math.floor(movement.z());
        int state = world.state(x, y, z);
        if ((state == 0 || states.has(state, StateTable.StateFlag.AIR))) {
            int below = world.state(x, y - 1, z);
            if (below > 0 && fenceLike(blocks.blockOfState(below))) {
                state = below;
            }
        }
        int blockId = state > 0 ? blocks.blockOfState(state) : 0;
        float multiplier = blockId == hayBlockId ? 0.2F
                : (blockId == slimeBlockId && !movement.crouching()) ? 0.0F : 1.0F;
        int damage = (int) Math.ceil((distance - 3.0F - (jumpBoost >= 0 ? jumpBoost + 1 : 0)) * multiplier);
        if (damage <= 0) {
            return;
        }
        self(movement, damage > 4 ? "entity.player.big_fall" : "entity.player.small_fall", 1.0F, 1.0F);
        if (state > 0) {
            StateTable.SoundType sound = soundType(state);
            if (sound != null && sound.fall() != null && !sound.fall().isEmpty()) {
                self(movement, sound.fall(), sound.volume() * 0.5F, sound.pitch() * 0.75F);
            }
        }
    }

    private void self(ModernMovement movement, String event, float volume, float pitch) {
        audio.play(event, SoundCategory.PLAYERS, movement.x(), movement.y(), movement.z(), volume, pitch, 0.0F);
    }

    private void at(int x, int y, int z, SoundCategory category, String event, float volume, float pitch) {
        audio.play(event, category, x + 0.5, y + 0.5, z + 0.5, volume, pitch, 0.0F);
    }

    /** {@code LevelEventHandler.globalLevelEvent}: heard globally, two blocks from the player toward the source. */
    private void broadcast(ModernSession.LevelEvent event, ModernMovement movement) {
        String sound = switch (event.type()) {
            case 1023 -> "entity.wither.spawn";
            case 1028 -> "entity.ender_dragon.death";
            case 1038 -> "block.end_portal.spawn";
            default -> null;
        };
        if (sound == null) {
            return;
        }
        double dx = event.x() - movement.x();
        double dy = event.y() - movement.y();
        double dz = event.z() - movement.z();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double sx = movement.x() + (dist > 0.0 ? dx / dist * 2.0 : 0.0);
        double sy = movement.y() + (dist > 0.0 ? dy / dist * 2.0 : 0.0);
        double sz = movement.z() + (dist > 0.0 ? dz / dist * 2.0 : 0.0);
        float volume = event.type() == 1028 ? 5.0F : 1.0F;
        audio.play(sound, SoundCategory.HOSTILE, sx, sy, sz, volume, 1.0F, 0.0F);
    }

    /** {@code LevelEventHandler.levelEvent} sound mappings for 26.3 and 26.4. */
    private void levelEvent(int type, int x, int y, int z, int data) {
        float slight = random.nextFloat() * 0.1F + 0.9F;
        float spread = (random.nextFloat() - random.nextFloat()) * 0.2F + 1.0F;
        switch (type) {
            case 1000 -> at(x, y, z, SoundCategory.BLOCKS, "block.dispenser.dispense", 1.0F, 1.0F);
            case 1001 -> at(x, y, z, SoundCategory.BLOCKS, "block.dispenser.fail", 1.0F, 1.2F);
            case 1009 -> at(x, y, z, SoundCategory.BLOCKS, "block.fire.extinguish", 0.5F,
                    2.6F + (random.nextFloat() - random.nextFloat()) * 0.8F);
            case 1010 -> playJukebox(x, y, z, data);
            case 1011 -> audio.stopKeyed(posKey(x, y, z));
            case 1015 -> at(x, y, z, SoundCategory.HOSTILE, "entity.ghast.warn", 10.0F, spread);
            case 1016 -> at(x, y, z, SoundCategory.HOSTILE, "entity.ghast.shoot", 10.0F, spread);
            case 1017 -> at(x, y, z, SoundCategory.HOSTILE, "entity.ender_dragon.shoot", 10.0F, spread);
            case 1018 -> at(x, y, z, SoundCategory.HOSTILE, "entity.blaze.shoot", 2.0F, spread);
            case 1019 -> at(x, y, z, SoundCategory.HOSTILE, "entity.zombie.attack_wooden_door", 2.0F, spread);
            case 1020 -> at(x, y, z, SoundCategory.HOSTILE, "entity.zombie.attack_iron_door", 2.0F, spread);
            case 1021 -> at(x, y, z, SoundCategory.HOSTILE, "entity.zombie.break_wooden_door", 2.0F, spread);
            case 1022 -> at(x, y, z, SoundCategory.HOSTILE, "entity.wither.break_block", 2.0F, spread);
            case 1024 -> at(x, y, z, SoundCategory.HOSTILE, "entity.wither.shoot", 2.0F, spread);
            case 1025 -> at(x, y, z, SoundCategory.NEUTRAL, "entity.bat.takeoff", 0.05F, spread);
            case 1026 -> at(x, y, z, SoundCategory.HOSTILE, "entity.zombie.infect", 2.0F, spread);
            case 1027 -> at(x, y, z, SoundCategory.HOSTILE, "entity.zombie_villager.converted", 2.0F, spread);
            case 1029 -> at(x, y, z, SoundCategory.BLOCKS, "block.anvil.destroy", 1.0F, slight);
            case 1030 -> at(x, y, z, SoundCategory.BLOCKS, "block.anvil.use", 1.0F, slight);
            case 1031 -> at(x, y, z, SoundCategory.BLOCKS, "block.anvil.land", 0.3F, slight);
            case 1032 -> at(x, y, z, SoundCategory.AMBIENT, "block.portal.travel", 0.25F,
                    random.nextFloat() * 0.4F + 0.8F);
            case 1033 -> at(x, y, z, SoundCategory.BLOCKS, "block.chorus_flower.grow", 1.0F, spread);
            case 1034 -> at(x, y, z, SoundCategory.BLOCKS, "block.chorus_flower.death", 1.0F, spread);
            case 1035 -> at(x, y, z, SoundCategory.BLOCKS, "block.brewing_stand.brew", 1.0F, slight);
            case 1039 -> at(x, y, z, SoundCategory.HOSTILE, "entity.phantom.bite", 0.3F, slight);
            case 1040 -> at(x, y, z, SoundCategory.HOSTILE, "entity.zombie.converted_to_drowned", 2.0F, spread);
            case 1041 -> at(x, y, z, SoundCategory.HOSTILE, "entity.husk.converted_to_zombie", 2.0F, spread);
            case 1042 -> at(x, y, z, SoundCategory.BLOCKS, "block.grindstone.use", 1.0F, slight);
            case 1043 -> at(x, y, z, SoundCategory.BLOCKS, "item.book.page_turn", 1.0F, slight);
            case 1044 -> at(x, y, z, SoundCategory.BLOCKS, "block.smithing_table.use", 1.0F, slight);
            case 1045 -> at(x, y, z, SoundCategory.BLOCKS, "block.pointed_dripstone.land", 2.0F, slight);
            case 1046 -> at(x, y, z, SoundCategory.BLOCKS, "block.pointed_dripstone.drip_lava_into_cauldron", 2.0F, slight);
            case 1047 -> at(x, y, z, SoundCategory.BLOCKS, "block.pointed_dripstone.drip_water_into_cauldron", 2.0F, slight);
            case 1048 -> at(x, y, z, SoundCategory.HOSTILE, "entity.skeleton.converted_to_stray", 2.0F, spread);
            case 1049 -> at(x, y, z, SoundCategory.BLOCKS, "block.crafter.craft", 1.0F, 1.0F);
            case 1050 -> at(x, y, z, SoundCategory.BLOCKS, "block.crafter.fail", 1.0F, 1.0F);
            case 1052 -> at(x, y, z, SoundCategory.BLOCKS, "block.sulfur_spike.land", 2.0F, slight);
            case 1053, 1054, 2002, 2007 -> at(x, y, z, SoundCategory.NEUTRAL, "entity.splash_potion.break", 1.0F, slight);
            case 1055 -> at(x, y, z, SoundCategory.BLOCKS, "block.icicle.land", 2.0F, slight);
            case 1056 -> at(x, y, z, SoundCategory.HOSTILE, "entity.zombie.converted_to_frostbite", 2.0F, spread);
            case 1057 -> at(x, y, z, SoundCategory.HOSTILE, "entity.frostbite.converted_to_zombie", 2.0F, spread);
            case 1058 -> at(x, y, z, SoundCategory.HOSTILE, "entity.drowned.converted_to_zombie", 2.0F, spread);
            case 1501 -> at(x, y, z, SoundCategory.BLOCKS, "block.lava.extinguish", 0.5F,
                    2.6F + (random.nextFloat() - random.nextFloat()) * 0.8F);
            case 1502 -> at(x, y, z, SoundCategory.BLOCKS, "block.redstone_torch.burnout", 0.5F,
                    2.6F + (random.nextFloat() - random.nextFloat()) * 0.8F);
            case 1503 -> at(x, y, z, SoundCategory.BLOCKS, "block.end_portal_frame.fill", 1.0F, 1.0F);
            case 1505 -> at(x, y, z, SoundCategory.BLOCKS, "item.bone_meal.use", 1.0F, 1.0F);
            case 2001 -> blockBroken(x, y, z, data);
            case 2006 -> at(x, y, z, SoundCategory.HOSTILE, "entity.dragon_fireball.explode", 1.0F, slight);
            case 2020 -> blockHit(x, y, z, data);
            case 3000 -> at(x, y, z, SoundCategory.BLOCKS, "block.end_gateway.spawn", 10.0F, spread);
            case 3001 -> at(x, y, z, SoundCategory.HOSTILE, "entity.ender_dragon.growl", 64.0F,
                    0.8F + random.nextFloat() * 0.3F);
            case 3006 -> at(x, y, z, SoundCategory.BLOCKS, "block.sculk.charge", 1.0F, slight);
            case 3007 -> at(x, y, z, SoundCategory.BLOCKS, "block.sculk_shrieker.shriek", 2.0F,
                    0.6F + random.nextFloat() * 0.4F);
            case 3011, 3012 -> at(x, y, z, SoundCategory.BLOCKS, "block.trial_spawner.spawn_mob", 1.0F, spread);
            case 3013, 3019 -> at(x, y, z, SoundCategory.BLOCKS, "block.trial_spawner.detect_player", 1.0F, spread);
            case 3014 -> at(x, y, z, SoundCategory.BLOCKS, "block.trial_spawner.eject_item", 1.0F, spread);
            case 3015 -> at(x, y, z, SoundCategory.BLOCKS, "block.vault.activate", 1.0F, spread);
            case 3016 -> at(x, y, z, SoundCategory.BLOCKS, "block.vault.deactivate", 1.0F, spread);
            case 3020 -> at(x, y, z, SoundCategory.BLOCKS, "block.trial_spawner.ominous_activate", 1.0F, spread);
            case 3021 -> at(x, y, z, SoundCategory.BLOCKS, "block.trial_spawner.spawn_item", 1.0F, spread);
            default -> {
            }
        }
    }

    private void playJukebox(int x, int y, int z, int songId) {
        long key = posKey(x, y, z);
        List<ServerRegistries.Entry> songs = registries.entries("jukebox_song");
        if (songId < 0 || songId >= songs.size()) {
            audio.stopKeyed(key);
            return;
        }
        Nbt data = songs.get(songId).data();
        String event = null;
        if (data instanceof NbtCompound compound) {
            event = readSoundId(compound.get("sound_event"));
        }
        if (event != null && !event.isEmpty()) {
            audio.playKeyed(key, event, x + 0.5, y + 0.5, z + 0.5, 4.0F, 1.0F);
        } else {
            audio.stopKeyed(key);
        }
    }

    private static long posKey(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) y & 0xFFFL) << 26 | ((long) z & 0x3FFFFFFL);
    }

    /** Resolves a block state's sound set on both 26.3 ({@code soundType}) and 26.4 ({@code soundSet} registry). */
    StateTable.SoundType soundType(int state) {
        if (state < 0 || state >= blocks.stateCount()) {
            return DEFAULT_SOUND;
        }
        StateTable.SoundType direct = states.soundType(state);
        if (direct != null) {
            return direct;
        }
        String setName = states.soundSet(state);
        if (setName == null || "none".equals(setName) || "empty".equals(setName)) {
            return null;
        }
        return soundSetCache.computeIfAbsent(setName, this::resolveSoundSet);
    }

    private StateTable.SoundType resolveSoundSet(String name) {
        List<ServerRegistries.Entry> entries = registries.entries("block_sound_set");
        for (ServerRegistries.Entry entry : entries) {
            if (name.equals(entry.name()) && entry.data() instanceof NbtCompound c) {
                String brk = readSoundId(c.get("break_sound"));
                String step = readSoundId(c.get("step_sound"));
                String place = readSoundId(c.get("place_sound"));
                String hit = readSoundId(c.get("hit_sound"));
                String fall = readSoundId(c.get("fall_sound"));
                float volume = readFloat(c.get("volume"), 1.0F);
                float pitch = readFloat(c.get("pitch"), 1.0F);
                return new StateTable.SoundType(brk, step, place, hit, fall, volume, pitch);
            }
        }
        // Fall back to the release's baked vanilla block_sound_set defaults (26.4+), then naming convention.
        StateTable.SoundType baked = states.defaultSoundSet(name);
        if (baked != null) {
            return baked;
        }
        return new StateTable.SoundType("block." + name + ".break", "block." + name + ".step",
                "block." + name + ".place", "block." + name + ".hit", "block." + name + ".fall",
                "anvil".equals(name) ? 0.3F : 1.0F, "metal".equals(name) ? 1.5F : 1.0F);
    }

    private static String readSoundId(Nbt value) {
        if (value instanceof NbtString s) {
            return stripNamespace(s.value());
        }
        if (value instanceof NbtCompound c) {
            String id = c.getString("sound_id");
            return id.isEmpty() ? null : stripNamespace(id);
        }
        return null;
    }

    private static float readFloat(Nbt value, float fallback) {
        if (value instanceof NbtNumber n) {
            return switch (n) {
                case NbtNumber.OfByte b -> b.value();
                case NbtNumber.OfShort s -> s.value();
                case NbtNumber.OfInt i -> i.value();
                case NbtNumber.OfLong l -> l.value();
                case NbtNumber.OfFloat f -> f.value();
                case NbtNumber.OfDouble d -> (float) d.value();
            };
        }
        return fallback;
    }

    private static String stripNamespace(String id) {
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    private boolean fenceLike(int blockId) {
        String name = blocks.name(blockId);
        return name != null && (name.endsWith("_fence") || name.endsWith("_fence_gate") || name.endsWith("_wall"));
    }
}
