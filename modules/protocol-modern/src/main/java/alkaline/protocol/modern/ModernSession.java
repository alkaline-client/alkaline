package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.net.Connection;
import alkaline.game.net.Login;
import alkaline.game.net.PacketBuffer;
import alkaline.version.Family;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * A play session with a 26.3+ server (the modern family, decision 0029). {@link #connect} runs handshake, login
 * and configuration on the calling thread; a reader thread then decodes play packets. Keep-alives and
 * chunk-batch acknowledgements are answered on that thread, world data goes into {@link #world()}, and the rest
 * becomes {@link Event}s the game thread drains in arrival order; pings are answered as they drain, in order with
 * the events around them. A server that reconfigures mid-play (Start Configuration) is followed through
 * configuration on the reader thread.
 *
 * <p>Packet ids come from the release's packet table in the version store; structures are ported from the
 * 26.3 decompile (each codec names its source class).
 */
public final class ModernSession implements AutoCloseable {
    /** What the game thread learns from the server, in arrival order. */
    public sealed interface Event {
    }

    /**
     * Login (26.3 {@code ClientboundLoginPacket} with {@code CommonPlayerSpawnInfo}). The world has been reset to
     * the dimension's range when this arrives. Game modes: 0 survival, 1 creative, 2 adventure, 3 spectator;
     * previous -1 when none.
     */
    public record JoinGame(int entityId, boolean hardcore, String dimension, ServerRegistries.DimensionType type,
                           int gameMode, int previousGameMode, int viewDistance, int simulationDistance,
                           boolean reducedDebugInfo, boolean flat, int seaLevel, boolean enforcesSecureChat)
            implements Event {
    }

    /** Respawn into a dimension; the world has been reset to its range. {@code keep}: attributes 1, entity data 2. */
    public record Respawn(String dimension, ServerRegistries.DimensionType type, int gameMode, int previousGameMode,
                          boolean flat, int keep) implements Event {
    }

    /**
     * Player Position: a teleport the client must accept with {@link #acceptTeleport} after applying it.
     * {@code relative} bits (26.3 {@code Relative}): x 1, y 2, z 4, yaw 8, pitch 16, delta x 32, delta y 64,
     * delta z 128, rotate delta 256. Relative fields are offsets from the player's current values.
     */
    public record Teleport(int id, double x, double y, double z, double motionX, double motionY, double motionZ,
                           float yaw, float pitch, int relative) implements Event {
    }

    /** Player Rotation: the server turned the player. */
    public record Rotate(float yaw, boolean relativeYaw, float pitch, boolean relativePitch) implements Event {
    }

    public record Health(float health, int food, float saturation) implements Event {
    }

    /** System chat; {@code overlay} shows it above the hotbar. {@code component} is the NBT text component. */
    public record SystemChat(String text, Nbt component, boolean overlay) implements Event {
    }

    /** Game Event: 3 game mode change, 7 rain level, 13 level chunks load start... */
    public record GameEvent(int type, float value) implements Event {
    }

    /** The world spawn the compass points to. */
    public record SpawnPosition(String dimension, int x, int y, int z, float yaw, float pitch) implements Event {
    }

    /** The center of the chunks the server keeps loaded around the player. */
    public record ChunkCenter(int chunkX, int chunkZ) implements Event {
    }

    public record ChunkLoaded(int chunkX, int chunkZ) implements Event {
    }

    public record ChunkUnloaded(int chunkX, int chunkZ) implements Event {
    }

    /** A block changed (already applied to the world). */
    public record BlockChanged(int x, int y, int z, int state) implements Event {
    }

    /** Game time in ticks. */
    public record Time(long gameTime) implements Event {
    }

    /** The server ran configuration again (a proxy switching servers); a new JoinGame follows. */
    public record Reconfigured(String brand) implements Event {
    }

    public record Disconnected(String reason) implements Event {
    }

    /** Slots changed: {@code slot} -1 when the whole container was replaced. {@link #inventory()} has them. */
    public record InventoryChanged(int containerId, int slot) implements Event {
    }

    /** The server opened a container ({@code menuType}: built-in {@code menu} registry id). */
    public record ContainerOpened(int containerId, int menuType, String title) implements Event {
    }

    public record ContainerClosed(int containerId) implements Event {
    }

    /** The server selected a hotbar slot, 0..8. */
    public record HeldSlot(int slot) implements Event {
    }

    /**
     * A chat line from a player (or a disguised message, sender null). {@code signed} tells whether its author
     * signed it; Alkaline does not verify signatures, it only acknowledges them.
     */
    public record PlayerChat(UUID sender, String senderName, String text, boolean signed) implements Event {
    }

    /**
     * ClientboundSetEquipmentPacket: items now in an entity's equipment slots, by EquipmentSlot id (0 main hand,
     * 1 off hand, 2 feet, 3 legs, 4 chest, 5 head, 6 body, 7 saddle); an empty stack clears the slot.
     */
    public record Equipment(int entityId, int[] slots, ModernItemStack[] stacks) implements Event {
    }

    /** ClientboundSwingAnimationPacket: an entity swings a hand (0 main, 1 off) with a swing type and duration. */
    public record Swing(int entityId, int hand, int type, int durationTicks) implements Event {
    }

    /** ClientboundAnimatePacket: 0 wake up, 1 critical hit, 2 magic critical hit (particles at the entity). */
    public record Animate(int entityId, int action) implements Event {
    }

    /** ClientboundEntityEventPacket: Entity.handleEntityEvent's id (death 3, totem 35, and others). */
    public record EntityEvent(int entityId, int event) implements Event {
    }

    /** ClientboundHurtAnimationPacket: the entity flashes and tilts as hit from {@code yaw}. */
    public record HurtAnimation(int entityId, float yaw) implements Event {
    }

    /**
     * ClientboundDamageEventPacket: the entity took damage of a damage_type registry id, caused by entity
     * {@code causeId} through {@code directId} (-1 for none), from {@code position} (null when not sent).
     */
    public record Damage(int entityId, int damageType, int causeId, int directId, double[] position)
            implements Event {
    }

    /** Another entity appeared; {@link #entities()} tracks it from now on. */
    public record EntityAdded(int entityId, int type) implements Event {
    }

    /** Entities left the client's view; {@link #entities()} no longer has them. */
    public record EntitiesRemoved(int[] entityIds) implements Event {
    }

    // ---- HUD state (ModernHud reads these; ModernPlayerList, ModernScoreboard and ModernBossBars hold them) -------

    /**
     * Player Info Update (26.3 {@code ClientboundPlayerInfoUpdatePacket}): {@code actions} has bit
     * {@link ModernPlayerList#ADD_PLAYER} and the others by Action id; each entry carries the fields of those
     * actions only. Apply with {@link ModernPlayerList#apply}.
     */
    public record PlayerInfo(int actions, java.util.List<PlayerInfoEntry> entries) implements Event {
    }

    /**
     * One player's fields from a Player Info Update. {@code name} and {@code properties} come with add player,
     * game mode 0..3, {@code displayName} null for the profile name.
     */
    public record PlayerInfoEntry(UUID uuid, String name, java.util.List<ModernLogin.Property> properties,
                                  int gameMode, boolean listed, int latency, Nbt displayName, int listOrder,
                                  boolean showHat) {
    }

    /** Player Info Remove: these players left the tab list. */
    public record PlayerInfoRemoved(java.util.List<UUID> uuids) implements Event {
    }

    /**
     * Set Objective: {@code method} 0 add, 1 remove, 2 change. A removal has an empty name, integer render type
     * and no format; {@code format} null when the objective uses the slot's default.
     */
    public record Objective(String name, int method, Nbt displayName, boolean hearts,
                            ModernScoreboard.NumberFormat format) implements Event {
    }

    /** Set Score: {@code display} replaces the owner's name and {@code format} the objective's, when not null. */
    public record Score(String owner, String objective, int value, Nbt display, ModernScoreboard.NumberFormat format)
            implements Event {
    }

    /** Reset Score: the owner's score in one objective, or in every objective when {@code objective} is null. */
    public record ScoreReset(String owner, String objective) implements Event {
    }

    /**
     * Set Display Objective: {@code slot} is 26.3 {@code DisplaySlot} (0 list, 1 sidebar, 2 below name, 3..18
     * the team colour sidebars), {@code objective} null to clear it.
     */
    public record DisplayObjective(int slot, String objective) implements Event {
    }

    /**
     * Set Player Team: {@code method} 0 add, 1 remove, 2 change, 3 join, 4 leave. {@code parameters} come with
     * add and change, {@code players} with add, join and leave.
     */
    public record Team(String name, int method, TeamParameters parameters, java.util.List<String> players)
            implements Event {
    }

    /**
     * A team's look: name tag visibility and collision rule by 26.3 id (0 always, 1 never, 2 other teams, 3 own
     * team), {@code color} a legacy colour index 0..15 or -1, {@code options} 1 friendly fire, 2 see invisible
     * team mates.
     */
    public record TeamParameters(Nbt displayName, Nbt prefix, Nbt suffix, int nameTagVisibility, int collisionRule,
                                 int color, int options) {
    }

    /** Set Title Text. */
    public record Title(Nbt text) implements Event {
    }

    /** Set Subtitle Text. */
    public record Subtitle(Nbt text) implements Event {
    }

    /** Set Titles Animation: fade in, stay and fade out, in ticks. */
    public record TitleTimes(int fadeIn, int stay, int fadeOut) implements Event {
    }

    /** Clear Titles: hide the title; {@code resetTimes} also restores the default times. */
    public record ClearTitles(boolean resetTimes) implements Event {
    }

    /** Set Action Bar Text: the line above the hotbar. */
    public record ActionBar(Nbt text) implements Event {
    }

    /** Tab List: the header and footer around the player list; {@link ModernPlayerList#apply} keeps them. */
    public record TabListText(Nbt header, Nbt footer) implements Event {
    }

    /** Set Experience: the bar's fill 0..1, the level and the total points. */
    public record Experience(float progress, int level, int total) implements Event {
    }

    /** Cooldown: an item cooldown group ({@code minecraft:ender_pearl}...) for {@code ticks}, 0 to end it. */
    public record Cooldown(String group, int ticks) implements Event {
    }

    /**
     * Boss Event: {@code operation} 0 add, 1 remove, 2 progress, 3 name, 4 style, 5 properties; fields the
     * operation does not carry are null, NaN or -1. Colour 0 pink .. 6 white, overlay 0 progress, 1..4 notched
     * 6, 10, 12, 20; flags 1 darken screen, 2 boss music, 4 world fog. Apply with {@link ModernBossBars#apply}.
     */
    public record BossBar(UUID id, int operation, Nbt name, float progress, int color, int overlay, int flags)
            implements Event {
    }

    // ---- sounds and particles (ModernEffects reads these) ----------------------------------------------------

    /**
     * Sound (26.3 {@code ClientboundSoundPacket}) at a point: {@code sound} a sound_event name without the
     * {@code minecraft:} namespace, {@code range} a fixed hearing range or NaN for the volume's; {@code source}
     * 26.3 {@code SoundSource} (0 master, 1 music, 2 records, 3 weather, 4 blocks, 5 hostile, 6 neutral, 7 players,
     * 8 ambient, 9 voice, 10 ui); {@code seed} picks the variant.
     */
    public record Sound(String sound, float range, int source, double x, double y, double z, float volume,
                        float pitch, long seed) implements Event {
    }

    /** Sound Entity: as {@link Sound}, following an entity. */
    public record EntitySound(String sound, float range, int source, int entityId, float volume, float pitch,
                              long seed) implements Event {
    }

    /** Stop Sound: {@code source} -1 for every source, {@code sound} null for every sound. */
    public record StopSound(int source, String sound) implements Event {
    }

    /**
     * Level Particles: {@code count} particles of a particle_type name, spread around the point by a gaussian of
     * the spreads; {@code count} 0 sends one particle moving by the speeds. {@code randomization} 26.3
     * {@code RandomizationType}: 0 default, 1 alternative, 2 alternative with speed.
     */
    public record Particles(String particle, ModernEffects.ParticleOptions options, boolean overrideLimiter,
                            boolean alwaysShow, double x, double y, double z, float spreadX, float spreadY,
                            float spreadZ, float speedX, float speedY, float speedZ, int count, int randomization)
            implements Event {
    }

    /**
     * Level Event (26.3 {@code LevelEvent} ids: 1000-range sounds, 2000-range particles such as 2001 block break
     * with the state id as {@code data}); {@code global} plays it for every player whatever the distance.
     */
    public record LevelEvent(int type, int x, int y, int z, int data, boolean global) implements Event {
    }

    /** Block Event: a block's action (note block, piston, chest lid, bell...) by block name, type and data. */
    public record BlockEvent(int x, int y, int z, int type, int data, String block) implements Event {
    }

    /**
     * Block Entity Data changed a block entity in {@link #world()} (a sign's text, a banner's patterns, a
     * skull's owner); {@code type} is its block_entity_type name. Rebuild what draws it.
     */
    public record BlockEntityChanged(int x, int y, int z, String type) implements Event {
    }

    /** Update Attributes for the local player; hand to {@link ModernAttributes#apply}. */
    public record Attributes(java.util.List<ModernAttributes.Snapshot> snapshots) implements Event {
    }

    /** Set Entity Motion for the local player: its velocity is replaced (knockback). */
    public record Motion(double x, double y, double z) implements Event {
    }

    /** An explosion pushed the local player: the velocity is added. */
    public record Knockback(double x, double y, double z) implements Event {
    }

    /** Player Abilities. */
    public record Abilities(boolean invulnerable, boolean flying, boolean mayFly, boolean instabuild,
                            float flyingSpeed, float walkingSpeed) implements Event {
    }

    /**
     * Update Mob Effect or Remove Mob Effect for the local player, by built-in {@code mob_effect} id; a removal
     * has amplifier -1.
     */
    public record Effect(int effect, int amplifier, int durationTicks) implements Event {
    }

    /** The local player's shared entity flags (Set Entity Data index 0): 0x80 gliding, 0x10 swimming... */
    public record SharedFlags(int flags) implements Event {
    }

    /**
     * The world border changed; hand to {@link ModernWorldBorder}. Initialize: center, sizes and lerp ticks;
     * a center or size change leaves the other fields NaN, and {@code lerpTicks} is 0 for an immediate size.
     */
    public record Border(double centerX, double centerZ, double oldSize, double newSize, long lerpTicks,
                         int absoluteMaxSize) implements Event {
        /** Applies this change to a border. */
        public void applyTo(ModernWorldBorder border) {
            if (absoluteMaxSize > 0) {
                border.initialize(centerX, centerZ, oldSize, newSize, lerpTicks, absoluteMaxSize);
            } else if (!Double.isNaN(centerX)) {
                border.setCenter(centerX, centerZ);
            } else if (lerpTicks > 0) {
                border.lerpSizeBetween(oldSize, newSize, lerpTicks);
            } else {
                border.setSize(newSize);
            }
        }
    }

    /**
     * A change to the world, applied when the game thread drains it: like vanilla, which handles packets on the
     * main thread, the world changes in order with pings, so a server that brackets changes with pings (anticheats
     * do) knows exactly which world each client tick ran in.
     */
    private record WorldChange(Change change) implements Event {
        interface Change {
            void apply() throws IOException;
        }
    }

    /** Block Entity Data, applied as it drains and reported as {@link BlockEntityChanged} when it took. */
    private record BlockEntityUpdate(ChunkColumn.BlockEntity update) implements Event {
    }

    /** A ping, answered with a pong when the game thread drains it (see {@link #drainEvents}). */
    private record Ping(int id) implements Event {
    }

    /** A packet this release's port cannot decode yet (a component without a reader); it was skipped. */
    public record Unreadable(String packet, String reason) implements Event {
    }

    private static final int READ_TIMEOUT_MILLIS = 30_000;
    private static final int MAX_SECTION_UPDATES = 4096;

    private final Connection connection;
    private final VersionData version;
    private final PacketIds ids;
    private final ServerRegistries registries = new ServerRegistries();
    private final Map<String, byte[]> cookies = new HashMap<>();
    private final ServerPolicy policy;
    private final ClientOptions options;
    private final ConcurrentLinkedQueue<Event> events = new ConcurrentLinkedQueue<>();
    private final ModernWorld world;
    private long pongs;
    private final ModernInventory inventory = new ModernInventory();
    private final ModernEntities entities;
    private final ItemCodec items;
    private final ModernEffects effects;
    private final ModernHud hud;
    private final Registries.Registry blockEntityTypes;
    private final ModernChat chat;
    private final MovementSync movementSync = new MovementSync(this);
    private ModernLogin.Profile profile;
    /** The local player's entity id from Login; reader thread writes, game thread reads for Player Command. */
    private volatile int playerEntityId = Integer.MIN_VALUE;
    private volatile String brand;
    private volatile Set<String> features = Set.of();
    /** False while the server reconfigures: play packets from the game thread are dropped, not misread. */
    private volatile boolean playing;
    private ChunkDecoder decoder;
    private Thread reader;
    // Chunk batch pacing (26.3 ChunkBatchSizeCalculator); reader thread only.
    private double nanosPerChunk = 2_000_000.0;
    private int oldSamples = 1;
    private long batchStart = System.nanoTime();

    private ModernSession(Connection connection, VersionData version, ServerPolicy policy, ClientOptions options) {
        this.connection = connection;
        this.version = version;
        this.ids = new PacketIds(version.packets());
        this.policy = policy;
        this.options = options;
        this.world = new ModernWorld(version.minSectionY(), version.maxSectionY() - version.minSectionY() + 1,
                version.blocks());
        this.entities = new ModernEntities(version.entities(), version.registries().get("entity_type").id("player"));
        this.items = new ItemCodec(version);
        this.effects = new ModernEffects(version, items);
        this.hud = new ModernHud(version);
        this.blockEntityTypes = version.registries().get("block_entity_type");
        this.chat = new ModernChat(connection, ids, registries);
    }

    /**
     * Connects, logs in, runs configuration and starts the reader thread.
     *
     * @param version     a modern release from the version store, matching the server's protocol
     * @param hostAsTyped the host the player typed (proxies route on it)
     * @param profileId   the account's profile id, or null for an offline name
     * @param session     the session join for online-mode servers, or null for offline-mode servers only
     */
    public static ModernSession connect(VersionData version, String host, int port, String hostAsTyped,
                                        String username, UUID profileId, Login.SessionJoin session,
                                        ServerPolicy policy, ClientOptions options) throws IOException {
        if (version.family() != Family.MODERN) {
            throw new IllegalArgumentException(version.id() + " is not a modern-family release.");
        }
        Connection connection = Connection.open(host, port, 10_000);
        ModernSession result = new ModernSession(connection, version, policy, options);
        try {
            connection.readTimeout(READ_TIMEOUT_MILLIS);
            result.profile = ModernLogin.login(connection, result.ids, version.protocol(), hostAsTyped, port,
                    username, profileId, session, result.cookies);
            result.configure(true);
            result.reader = Thread.ofPlatform().name("alkaline-modern-reader").daemon().start(result::readLoop);
            return result;
        } catch (IOException | RuntimeException failure) {
            connection.close();
            throw failure;
        }
    }

    public ModernLogin.Profile profile() {
        return profile;
    }

    public VersionData version() {
        return version;
    }

    public ModernWorld world() {
        return world;
    }

    public ServerRegistries registries() {
        return registries;
    }

    public ModernInventory inventory() {
        return inventory;
    }

    /**
     * The other entities the server tracks for this client. Game thread only: updates land as
     * {@link #drainEvents} runs, and the game calls {@link ModernEntities#tick} once per client tick.
     */
    public ModernEntities entities() {
        return entities;
    }

    /** Whether the server enforces secure chat (from its Login packet). */
    public boolean enforcesSecureChat() {
        return chat.enforcesSecureChat();
    }

    /** Whether this session signs its chat (only after {@link #enableChatSigning}). */
    public boolean signsChat() {
        return chat.signing();
    }

    /** The server's brand, or null if it sent none. */
    public String brand() {
        return brand;
    }

    /** Enabled feature flags from the last configuration. */
    public Set<String> features() {
        return features;
    }

    /** Pongs sent so far (diagnostics: which pings a tick had answered). */
    public long pongs() {
        return pongs;
    }

    public boolean isClosed() {
        return connection.isClosed();
    }

    /**
     * Hands every queued event to {@code sink}, in arrival order, applies the world changes and answers the
     * server's pings between them.
     * Vanilla answers Ping on its game thread in order with the packets around it, and anticheats rely on that:
     * Grim brackets a teleport with pings and accepts it only if the teleport's acknowledgement comes before the
     * pong of the ping after it. Answering pings on the reader thread let the pong overtake the acknowledgement.
     */
    public void drainEvents(Consumer<Event> sink) {
        for (Event event; (event = events.poll()) != null; ) {
            if (event instanceof WorldChange change) {
                try {
                    change.change().apply();
                } catch (IOException | RuntimeException failure) {
                    sink.accept(new Unreadable("world change", String.valueOf(failure.getMessage())));
                }
                continue;
            }
            if (event instanceof BlockEntityUpdate(ChunkColumn.BlockEntity update)) {
                if (world.updateBlockEntity(update)) {
                    sink.accept(new BlockEntityChanged(update.x(), update.y(), update.z(),
                            blockEntityTypes.name(update.type())));
                }
                continue;
            }
            if (event instanceof Ping ping) {
                try {
                    sendPlay(ids.playPong, new PacketBuffer().writeInt(ping.id()));
                    pongs++;
                } catch (IOException failure) {
                    // the reader thread reports the lost connection as Disconnected
                }
                continue;
            }
            sink.accept(event);
        }
    }

    // ---- serverbound ------------------------------------------------------------------------------------

    /**
     * Accepts a teleport with the position and rotation the player has after applying it, as 26.3's
     * {@code handleMovePlayer} does. The server ignores movement until the latest teleport is accepted.
     */
    public void acceptTeleport(int id, double x, double y, double z, float yaw, float pitch) throws IOException {
        sendPlay(ids.playAcceptTeleportation, new PacketBuffer().writeVarInt(id).writeDouble(x).writeDouble(y)
                .writeDouble(z).writeFloat(yaw).writeFloat(pitch));
    }

    public void sendPositionRotation(double x, double y, double z, float yaw, float pitch, boolean onGround,
                                     boolean horizontalCollision) throws IOException {
        sendPlay(ids.playMovePosRot, new PacketBuffer().writeDouble(x).writeDouble(y).writeDouble(z)
                .writeFloat(yaw).writeFloat(pitch).writeByte(moveFlags(onGround, horizontalCollision)));
    }

    public void sendPosition(double x, double y, double z, boolean onGround, boolean horizontalCollision)
            throws IOException {
        sendPlay(ids.playMovePos, new PacketBuffer().writeDouble(x).writeDouble(y).writeDouble(z)
                .writeByte(moveFlags(onGround, horizontalCollision)));
    }

    public void sendRotation(float yaw, float pitch, boolean onGround, boolean horizontalCollision)
            throws IOException {
        sendPlay(ids.playMoveRot, new PacketBuffer().writeFloat(yaw).writeFloat(pitch)
                .writeByte(moveFlags(onGround, horizontalCollision)));
    }

    public void sendStatusOnly(boolean onGround, boolean horizontalCollision) throws IOException {
        sendPlay(ids.playMoveStatusOnly, new PacketBuffer().writeByte(moveFlags(onGround, horizontalCollision)));
    }

    /** Player Input: the movement keys held this tick. */
    public void sendInput(ModernMovement.Input input) throws IOException {
        sendPlay(ids.playPlayerInput, new PacketBuffer().writeByte(input.flags()));
    }

    /** Player Command 1 or 2: the player started or stopped sprinting. */
    public void sendSprinting(boolean sprinting) throws IOException {
        sendPlay(ids.playPlayerCommand, new PacketBuffer().writeVarInt(playerEntityId).writeVarInt(sprinting ? 1 : 2)
                .writeVarInt(0));
    }

    /** Player Command 6: the client started gliding. */
    public void sendStartFallFlying() throws IOException {
        sendPlay(ids.playPlayerCommand, new PacketBuffer().writeVarInt(playerEntityId).writeVarInt(6).writeVarInt(0));
    }

    /** Client Command PERFORM_RESPAWN (enum ordinal 0): the death screen's respawn button. */
    public void sendRespawn() throws IOException {
        sendPlay(ids.playClientCommand, new PacketBuffer().writeVarInt(0));
    }

    /** Player Abilities: the client toggled creative flight. */
    public void sendFlying(boolean flying) throws IOException {
        sendPlay(ids.playPlayerAbilitiesOut, new PacketBuffer().writeByte(flying ? 2 : 0));
    }

    /**
     * Reports a tick's movement the way vanilla does (see {@link MovementSync}); call once per client tick after
     * {@link ModernMovement#tick}, before {@link #sendTickEnd}. Game thread only.
     */
    public void sendMovement(ModernMovement movement) throws IOException {
        movementSync.send(movement);
    }

    /** Client Tick End: sent once at the end of every client tick, after that tick's movement. */
    public void sendTickEnd() throws IOException {
        sendPlay(ids.playClientTickEnd, null);
    }

    /**
     * Player Loaded: the client's level is ready around the player (vanilla sends it when the loading screen
     * closes). Until then, or a 60-tick timeout, the server keeps the player invulnerable and still.
     */
    public void sendPlayerLoaded() throws IOException {
        sendPlay(ids.playPlayerLoaded, null);
    }

    public void sendClientInformation(ClientOptions changed) throws IOException {
        PacketBuffer body = new PacketBuffer();
        changed.write(body);
        sendPlay(ids.playClientInformation, body);
    }

    /** An unsigned command, without the leading slash (26.3 {@code ServerboundChatCommandPacket}). */
    public void sendChatCommand(String command) throws IOException {
        sendPlay(ids.playChatCommand, new PacketBuffer().writeString(command));
    }

    /**
     * Sends a chat line; a leading slash sends it as a command. Returns null when sent, or the reason it was
     * not (unsigned chat on a server that enforces secure chat; see {@link ModernChat}).
     */
    public String sendChat(String text) throws IOException {
        if (!playing) {
            return "Not in play.";
        }
        if (text.startsWith("/")) {
            sendChatCommand(text.substring(1));
            return null;
        }
        return chat.send(text);
    }

    /**
     * Opts this session into signed chat with the account's keys (Mojang's {@code player/certificates}). Off by
     * default: unsigned chat cannot be reported. Commands still go unsigned (signing command arguments needs
     * the server's command tree, which Alkaline does not parse yet).
     */
    public void enableChatSigning(ChatKeys keys) throws IOException {
        chat.enableSigning(profile.uuid(), keys);
    }

    /** 26.3 {@code ContainerInput}, by wire id. */
    public enum ClickType { PICKUP, QUICK_MOVE, SWAP, CLONE, THROW, QUICK_CRAFT, PICKUP_ALL }

    /**
     * Clicks a slot (26.3 {@code ServerboundContainerClickPacket}). No slots are claimed as changed and the
     * cursor is claimed empty, so the server answers with the true result for every slot the click touched.
     *
     * @param button mouse button (0 left, 1 right), hotbar index for {@link ClickType#SWAP} (40 offhand), or the
     *               drag stage for {@link ClickType#QUICK_CRAFT}
     */
    public void click(int containerId, int slot, int button, ClickType type) throws IOException {
        sendPlay(ids.playContainerClick, new PacketBuffer().writeVarInt(containerId)
                .writeVarInt(inventory.stateId(containerId)).writeShort(slot).writeByte(button)
                .writeVarInt(type.ordinal()).writeVarInt(0).writeBoolean(false));
    }

    public void closeContainer(int containerId) throws IOException {
        sendPlay(ids.playContainerCloseOut, new PacketBuffer().writeVarInt(containerId));
        inventory.close(containerId);
    }

    /** Selects a hotbar slot, 0..8. */
    public void selectHotbar(int slot) throws IOException {
        inventory.setHeldSlot(slot);
        sendPlay(ids.playSetCarriedItem, new PacketBuffer().writeShort(slot));
    }

    /** Swaps the held item with the offhand (Player Action 7). */
    public void swapOffhand() throws IOException {
        playerAction(7);
    }

    /** Drops the held item: one, or the whole stack (Player Action 5 or 4). */
    public void dropHeld(boolean wholeStack) throws IOException {
        playerAction(wholeStack ? 4 : 5);
    }

    private void playerAction(int action) throws IOException {
        sendPlay(ids.playPlayerAction, new PacketBuffer().writeVarInt(action).writeLong(0).writeByte(0)
                .writeVarInt(0));
    }

    private void sendPlay(int id, PacketBuffer body) throws IOException {
        if (playing) {
            connection.send(id, body);
        }
    }

    private static int moveFlags(boolean onGround, boolean horizontalCollision) {
        return (onGround ? 1 : 0) | (horizontalCollision ? 2 : 0);
    }

    @Override
    public void close() {
        playing = false;
        connection.close();
        Thread thread = reader;
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(2000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- reader thread ----------------------------------------------------------------------------------

    private void configure(boolean first) throws IOException {
        playing = false;
        ConfigurationPhase phase = new ConfigurationPhase(connection, ids, registries, policy, cookies);
        phase.run(first, options);
        brand = phase.brand();
        features = phase.features();
        decoder = new ChunkDecoder(version.minSectionY(), version.maxSectionY() - version.minSectionY() + 1,
                version.blocks().stateCount(), registries.size("worldgen/biome"));
        playing = true;
    }

    private void readLoop() {
        String reason = "Connection closed";
        try {
            while (!connection.isClosed()) {
                PacketBuffer packet = connection.read();
                int id = packet.readVarInt();
                String gone = handle(id, packet);
                if (gone != null) {
                    reason = gone;
                    break;
                }
            }
        } catch (ModernLogin.RefusedException refused) {
            reason = refused.reason();
        } catch (ModernLogin.TransferException transfer) {
            reason = transfer.getMessage();
        } catch (IOException | RuntimeException failure) {
            if (!connection.isClosed()) {
                reason = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            }
        }
        playing = false;
        connection.close();
        events.add(new Disconnected(reason));
    }

    /** Handles one play packet; returns a disconnect reason when the session ends. */
    private String handle(int id, PacketBuffer packet) throws IOException {
        if (id == ids.playKeepAlive) {
            connection.send(ids.playKeepAliveOut, new PacketBuffer().writeLong(packet.readLong()));
        } else if (id == ids.playPing) {
            events.add(new Ping(packet.readInt()));
        } else if (id == ids.playLevelChunk) {
            ChunkColumn column = decoder.readChunk(packet);
            events.add(new WorldChange(() -> world.put(column)));
            events.add(new ChunkLoaded(column.x(), column.z()));
        } else if (id == ids.playChunkBatchStart) {
            batchStart = System.nanoTime();
        } else if (id == ids.playChunkBatchFinished) {
            connection.send(ids.playChunkBatchReceived, new PacketBuffer().writeFloat(batchFinished(packet.readVarInt())));
        } else if (id == ids.playForgetChunk) {
            long packed = packet.readLong();
            int x = (int) packed;
            int z = (int) (packed >> 32);
            events.add(new WorldChange(() -> world.remove(x, z)));
            events.add(new ChunkUnloaded(x, z));
        } else if (id == ids.playLightUpdate) {
            readLightUpdate(packet);
        } else if (id == ids.playBlockUpdate) {
            long position = packet.readLong();
            int state = state(packet.readVarInt());
            int x = blockX(position);
            int y = blockY(position);
            int z = blockZ(position);
            events.add(new WorldChange(() -> world.setState(x, y, z, state)));
            events.add(new BlockChanged(x, y, z, state));
        } else if (id == ids.playSectionBlocksUpdate) {
            readSectionUpdate(packet);
        } else if (id == ids.playPlayerPosition) {
            events.add(new Teleport(packet.readVarInt(), packet.readDouble(), packet.readDouble(),
                    packet.readDouble(), packet.readDouble(), packet.readDouble(), packet.readDouble(),
                    packet.readFloat(), packet.readFloat(), packet.readInt()));
        } else if (id == ids.playPlayerRotation && id >= 0) {
            events.add(new Rotate(packet.readFloat(), packet.readBoolean(), packet.readFloat(),
                    packet.readBoolean()));
        } else if (id == ids.playLogin) {
            events.add(readLogin(packet));
        } else if (id == ids.playRespawn) {
            events.add(readRespawn(packet));
        } else if (id == ids.playSetHealth) {
            events.add(new Health(packet.readFloat(), packet.readVarInt(), packet.readFloat()));
        } else if (id == ids.playGameEvent) {
            events.add(new GameEvent(packet.readUnsignedByte(), packet.readFloat()));
        } else if (id == ids.playSystemChat) {
            Nbt component = packet.readUnnamedNbt();
            events.add(new SystemChat(Text.plain(component), component, packet.readBoolean()));
        } else if (id == ids.playDefaultSpawn && id >= 0) {
            String dimension = ServerRegistries.shorten(packet.readString());
            long position = packet.readLong();
            events.add(new SpawnPosition(dimension, blockX(position), blockY(position), blockZ(position),
                    packet.readFloat(), packet.readFloat()));
        } else if (id == ids.playSetChunkCacheCenter && id >= 0) {
            events.add(new ChunkCenter(packet.readVarInt(), packet.readVarInt()));
        } else if (id == ids.playSetTime && id >= 0) {
            events.add(new Time(packet.readLong()));  // world clocks follow; not used yet
        } else if (id == ids.playUpdateTags) {
            ConfigurationPhase.readTags(packet, registries);
        } else if (id == ids.playStartConfiguration) {
            playing = false;
            connection.send(ids.playConfigurationAcknowledged, null);
            configure(false);
            events.add(new Reconfigured(brand));
        } else if (id == ids.playDisconnect) {
            return Text.plain(packet.readUnnamedNbt());
        } else if (id == ids.playCustomPayload) {
            if (packet.readString().equals("minecraft:brand")) {
                brand = packet.readString();
            }
        } else if (id == ids.playResourcePackPush && id >= 0) {
            ConfigurationPhase.answerResourcePack(connection, ids.playResourcePackOut, packet, policy);
        } else if (id == ids.playCookieRequest && id >= 0) {
            ModernLogin.answerCookie(connection, ids.playCookieResponse, packet.readString(), cookies);
        } else if (id == ids.playStoreCookie && id >= 0) {
            ConfigurationPhase.storeCookie(packet, cookies);
        } else if (id == ids.playTransfer && id >= 0) {
            return "Transferred to " + packet.readString() + ":" + packet.readVarInt();
        } else if (id == ids.playPlayerChat) {
            ModernChat.Line line = chat.readPlayerChat(packet);
            events.add(new PlayerChat(line.sender(), line.senderName(), line.text(), line.signed()));
        } else if (id == ids.playDisguisedChat) {
            ModernChat.Line line = chat.readDisguisedChat(packet);
            events.add(new PlayerChat(null, line.senderName(), line.text(), false));
        } else if (id == ids.playHeldSlot) {
            int slot = packet.readVarInt();
            inventory.setHeldSlot(slot);
            events.add(new HeldSlot(slot));
        } else if (id == ids.playOpenScreen) {
            int container = packet.readVarInt();
            int menu = packet.readVarInt();
            String title = Text.plain(packet.readUnnamedNbt());
            inventory.open(container, menu, title);
            events.add(new ContainerOpened(container, menu, title));
        } else if (id == ids.playContainerClose) {
            int container = packet.readVarInt();
            inventory.close(container);
            events.add(new ContainerClosed(container));
        } else if (id == ids.playContainerData) {
            inventory.setData(packet.readVarInt(), packet.readShort(), packet.readShort());
        } else if (id == ids.playUpdateAttributes) {
            readAttributes(packet);
        } else if (id == ids.playSetEntityMotion) {
            if (packet.readVarInt() == playerEntityId) {
                double[] motion = readLpVec3(packet);
                events.add(new Motion(motion[0], motion[1], motion[2]));
            }
        } else if (id == ids.playExplode) {
            packet.readDouble();  // center
            packet.readDouble();
            packet.readDouble();
            packet.readFloat();  // radius
            packet.readInt();  // block count
            if (packet.readBoolean()) {
                events.add(new Knockback(packet.readDouble(), packet.readDouble(), packet.readDouble()));
            }
            // particles and sound follow; not decoded yet
        } else if (id == ids.playPlayerAbilities) {
            int flags = packet.readByte();
            events.add(new Abilities((flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0,
                    packet.readFloat(), packet.readFloat()));
        } else if (id == ids.playUpdateMobEffect) {
            if (packet.readVarInt() == playerEntityId) {
                int effect = packet.readVarInt();
                int amplifier = packet.readVarInt();
                events.add(new Effect(effect, amplifier, packet.readVarInt()));
            }
        } else if (id == ids.playRemoveMobEffect) {
            if (packet.readVarInt() == playerEntityId) {
                events.add(new Effect(packet.readVarInt(), -1, 0));
            }
        } else if (id == ids.playSetEntityData) {
            ModernEntities.Data data = ModernEntities.readData(packet);
            if (data.id() == playerEntityId) {
                if (data.flags() >= 0) {
                    events.add(new SharedFlags(data.flags()));
                }
            } else if (data.flags() >= 0 || data.pose() >= 0) {
                entityChange(data);
            }
        } else if (id == ids.playAddEntity) {
            ModernEntities.Added added = ModernEntities.readAdd(packet);
            entityChange(added);
            events.add(new EntityAdded(added.id(), added.type()));
        } else if (id == ids.playRemoveEntities) {
            ModernEntities.Removed removed = ModernEntities.readRemove(packet);
            entityChange(removed);
            events.add(new EntitiesRemoved(removed.ids()));
        } else if (id == ids.playMoveEntityPos) {
            entityChange(ModernEntities.readMove(packet, true, false));
        } else if (id == ids.playMoveEntityPosRot) {
            entityChange(ModernEntities.readMove(packet, true, true));
        } else if (id == ids.playMoveEntityRot) {
            entityChange(ModernEntities.readMove(packet, false, true));
        } else if (id == ids.playEntityPositionSync) {
            entityChange(ModernEntities.readPositionSync(packet));
        } else if (id == ids.playTeleportEntity) {
            entityChange(ModernEntities.readTeleport(packet));
        } else if (id == ids.playRotateHead) {
            entityChange(ModernEntities.readHeadRotation(packet));
        } else if (id == ids.playSetEquipment) {
            try {
                events.add(readEquipment(packet));
            } catch (IOException failure) {
                // Framed on its own: an item the port cannot decode skips this packet only.
                events.add(new Unreadable("set_equipment", failure.getMessage()));
            }
        } else if (id == ids.playSwingAnimation) {
            int entity = packet.readVarInt();
            int hand = packet.readVarInt();
            int type = packet.readVarInt();
            events.add(new Swing(entity, hand, type, packet.readVarInt()));
        } else if (id == ids.playAnimate) {
            events.add(new Animate(packet.readVarInt(), packet.readUnsignedByte()));
        } else if (id == ids.playEntityEvent) {
            events.add(new EntityEvent(packet.readInt(), packet.readByte()));
        } else if (id == ids.playHurtAnimation) {
            events.add(new HurtAnimation(packet.readVarInt(), packet.readFloat()));
        } else if (id == ids.playDamageEvent) {
            int entity = packet.readVarInt();
            int type = packet.readVarInt();
            int cause = packet.readVarInt() - 1;
            int direct = packet.readVarInt() - 1;
            double[] position = packet.readBoolean()
                    ? new double[]{packet.readDouble(), packet.readDouble(), packet.readDouble()} : null;
            events.add(new Damage(entity, type, cause, direct, position));
        } else if (id == ids.playPlayerInfoUpdate) {
            events.add(ModernHud.readPlayerInfo(packet));
        } else if (id == ids.playPlayerInfoRemove) {
            events.add(ModernHud.readPlayerInfoRemove(packet));
        } else if (id == ids.playSetObjective) {
            events.add(hud.readObjective(packet));
        } else if (id == ids.playSetScore) {
            events.add(hud.readScore(packet));
        } else if (id == ids.playResetScore) {
            events.add(new ScoreReset(packet.readString(), packet.readBoolean() ? packet.readString() : null));
        } else if (id == ids.playSetDisplayObjective) {
            int slot = packet.readVarInt();
            String objective = packet.readString();
            events.add(new DisplayObjective(slot, objective.isEmpty() ? null : objective));
        } else if (id == ids.playSetPlayerTeam) {
            events.add(ModernHud.readTeam(packet));
        } else if (id == ids.playSetTitleText) {
            events.add(new Title(packet.readUnnamedNbt()));
        } else if (id == ids.playSetSubtitleText) {
            events.add(new Subtitle(packet.readUnnamedNbt()));
        } else if (id == ids.playSetTitlesAnimation) {
            events.add(new TitleTimes(packet.readInt(), packet.readInt(), packet.readInt()));
        } else if (id == ids.playClearTitles) {
            events.add(new ClearTitles(packet.readBoolean()));
        } else if (id == ids.playSetActionBarText) {
            events.add(new ActionBar(packet.readUnnamedNbt()));
        } else if (id == ids.playTabList) {
            events.add(new TabListText(packet.readUnnamedNbt(), packet.readUnnamedNbt()));
        } else if (id == ids.playSetExperience) {
            events.add(new Experience(packet.readFloat(), packet.readVarInt(), packet.readVarInt()));
        } else if (id == ids.playCooldown) {
            events.add(new Cooldown(packet.readString(), packet.readVarInt()));
        } else if (id == ids.playBossEvent) {
            events.add(ModernHud.readBossEvent(packet));
        } else if (id == ids.playBlockEntityData) {
            // ClientboundBlockEntityDataPacket: position, block_entity_type id, the update tag
            long position = packet.readLong();
            int type = packet.readVarInt();
            if (type < 0 || type >= blockEntityTypes.size()) {
                throw new IOException("Block entity type " + type + " out of range " + blockEntityTypes.size() + ".");
            }
            NbtCompound tag = packet.readUnnamedNbt() instanceof NbtCompound compound ? compound : new NbtCompound();
            ChunkColumn.BlockEntity update = new ChunkColumn.BlockEntity(blockX(position), blockY(position),
                    blockZ(position), type, tag);
            events.add(new BlockEntityUpdate(update));
        } else if (id == ids.playSound) {
            events.add(effects.readSound(packet));
        } else if (id == ids.playSoundEntity) {
            events.add(effects.readEntitySound(packet));
        } else if (id == ids.playStopSound) {
            events.add(ModernEffects.readStopSound(packet));
        } else if (id == ids.playLevelParticles) {
            try {
                events.add(effects.readParticles(packet));
            } catch (IOException failure) {
                // Framed on its own: options the port misreads (an item component, a new type) skip this packet.
                events.add(new Unreadable("level_particles", failure.getMessage()));
            }
        } else if (id == ids.playLevelEvent) {
            events.add(ModernEffects.readLevelEvent(packet));
        } else if (id == ids.playBlockEvent) {
            events.add(effects.readBlockEvent(packet));
        } else if (id == ids.playInitializeBorder) {
            double centerX = packet.readDouble();
            double centerZ = packet.readDouble();
            double oldSize = packet.readDouble();
            double newSize = packet.readDouble();
            long lerpTicks = packet.readVarLong();
            events.add(new Border(centerX, centerZ, oldSize, newSize, lerpTicks, packet.readVarInt()));
        } else if (id == ids.playSetBorderCenter) {
            events.add(new Border(packet.readDouble(), packet.readDouble(), Double.NaN, Double.NaN, 0, 0));
        } else if (id == ids.playSetBorderLerpSize) {
            double oldSize = packet.readDouble();
            double newSize = packet.readDouble();
            events.add(new Border(Double.NaN, Double.NaN, oldSize, newSize, packet.readVarLong(), 0));
        } else if (id == ids.playSetBorderSize) {
            double size = packet.readDouble();
            events.add(new Border(Double.NaN, Double.NaN, size, size, 0, 0));
        } else if (id == ids.playContainerContent || id == ids.playContainerSlot || id == ids.playPlayerInventory
                || id == ids.playCursorItem) {
            readInventory(id, packet);
        }
        // Other play packets (maps, vehicles, recipes...) are not decoded yet; their frames are skipped.
        return null;
    }

    /** Queues an entity packet for the game thread, in order with the world changes and pings around it. */
    private void entityChange(ModernEntities.Update update) {
        events.add(new WorldChange(() -> update.applyTo(entities)));
    }

    /** ClientboundSetEquipmentPacket: slot bytes with the high bit set while more follow, each with a stack. */
    private Equipment readEquipment(PacketBuffer packet) throws IOException {
        int entity = packet.readVarInt();
        int[] slots = new int[8];
        ModernItemStack[] stacks = new ModernItemStack[8];
        int count = 0;
        int slot;
        do {
            slot = packet.readByte();
            if (count == slots.length) {
                slots = java.util.Arrays.copyOf(slots, count * 2);
                stacks = java.util.Arrays.copyOf(stacks, count * 2);
            }
            slots[count] = slot & 127;
            stacks[count++] = items.readStack(packet);
        } while ((slot & 0x80) != 0);
        return new Equipment(entity, java.util.Arrays.copyOf(slots, count), java.util.Arrays.copyOf(stacks, count));
    }

    /**
     * The four packets that carry item stacks. A stack the port cannot decode (a component without a reader)
     * skips the packet with an {@link Unreadable} event instead of ending the session: each packet is framed on
     * its own, so nothing after it is misread.
     */
    private void readInventory(int id, PacketBuffer packet) {
        try {
            if (id == ids.playContainerContent) {
                int container = packet.readVarInt();
                int state = packet.readVarInt();
                java.util.List<ModernItemStack> stacks = items.readStacks(packet);
                inventory.setContent(container, state, stacks, items.readStack(packet));
                events.add(new InventoryChanged(container, -1));
            } else if (id == ids.playContainerSlot) {
                int container = packet.readVarInt();
                int state = packet.readVarInt();
                int slot = packet.readShort();
                inventory.setSlot(container, state, slot, items.readStack(packet));
                events.add(new InventoryChanged(container, slot));
            } else if (id == ids.playPlayerInventory) {
                int index = packet.readVarInt();
                inventory.setInventorySlot(index, items.readStack(packet));
                events.add(new InventoryChanged(ModernInventory.PLAYER_MENU, -1));
            } else {
                inventory.setCarried(items.readStack(packet));
            }
            if (packet.remaining() != 0) {
                throw new IOException(packet.remaining() + " bytes left after the items");
            }
        } catch (IOException failure) {
            events.add(new Unreadable(ids.playContainerContent == id ? "container_set_content"
                    : ids.playContainerSlot == id ? "container_set_slot"
                    : ids.playPlayerInventory == id ? "set_player_inventory" : "set_cursor_item",
                    failure.getMessage()));
        }
    }

    /**
     * 26.3 {@code ClientboundUpdateAttributesPacket}: every attribute for the local player, the {@code scale} of
     * other entities (their box size).
     */
    private void readAttributes(PacketBuffer packet) throws IOException {
        int entityId = packet.readVarInt();
        Registries.Registry names = version.registries().get("attribute");
        int count = ConfigurationPhase.count(packet);
        java.util.List<ModernAttributes.Snapshot> snapshots = new java.util.ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String attribute = names.name(packet.readVarInt());
            double base = packet.readDouble();
            int modifierCount = ConfigurationPhase.count(packet);
            java.util.List<ModernAttributes.Modifier> modifiers = new java.util.ArrayList<>(modifierCount);
            for (int at = 0; at < modifierCount; at++) {
                String modifier = ServerRegistries.shorten(packet.readString());
                double amount = packet.readDouble();
                modifiers.add(new ModernAttributes.Modifier(modifier, amount, packet.readVarInt()));
            }
            if (attribute != null) {
                snapshots.add(new ModernAttributes.Snapshot(attribute, base, modifiers));
            }
        }
        if (entityId == playerEntityId) {
            events.add(new Attributes(snapshots));
            return;
        }
        for (ModernAttributes.Snapshot snapshot : snapshots) {
            if (snapshot.attribute().equals(ModernAttributes.SCALE)) {
                double scale = ModernAttributes.scale(snapshot);
                entityChange(entities -> entities.scale(entityId, scale));
            }
        }
    }

    /** 26.3 {@code LpVec3}: a velocity packed as three 15-bit fractions of a shared integer scale. */
    static double[] readLpVec3(PacketBuffer packet) throws IOException {
        int lowest = packet.readUnsignedByte();
        if (lowest == 0) {
            return new double[3];
        }
        int middle = packet.readUnsignedByte();
        long highest = packet.readInt() & 0xFFFFFFFFL;
        long buffer = highest << 16 | (long) middle << 8 | lowest;
        long scale = lowest & 3;
        if ((lowest & 4) != 0) {
            scale |= (packet.readVarInt() & 0xFFFFFFFFL) << 2;
        }
        return new double[] {unpackLp(buffer >> 3) * scale, unpackLp(buffer >> 18) * scale,
                unpackLp(buffer >> 33) * scale};
    }

    private static double unpackLp(long value) {
        return Math.min((double) (value & 32767L), 32766.0) * 2.0 / 32766.0 - 1.0;
    }

    /** 26.3 ChunkBatchSizeCalculator: a running average of nanoseconds per chunk, answered as chunks per tick. */
    private float batchFinished(int batchSize) {
        if (batchSize > 0) {
            double perChunk = (double) (System.nanoTime() - batchStart) / batchSize;
            double clamped = Math.clamp(perChunk, nanosPerChunk / 3.0, nanosPerChunk * 3.0);
            nanosPerChunk = (nanosPerChunk * oldSamples + clamped) / (oldSamples + 1);
            oldSamples = Math.min(49, oldSamples + 1);
        }
        return (float) (7_000_000.0 / nanosPerChunk);
    }

    private JoinGame readLogin(PacketBuffer packet) throws IOException {
        int entityId = packet.readInt();
        playerEntityId = entityId;
        boolean hardcore = packet.readBoolean();
        int levels = ConfigurationPhase.count(packet);
        for (int index = 0; index < levels; index++) {
            packet.readString();
        }
        packet.readVarInt();  // max players: unused since 1.8
        int viewDistance = packet.readVarInt();
        int simulationDistance = packet.readVarInt();
        boolean reducedDebugInfo = packet.readBoolean();
        packet.readBoolean();  // show death screen
        packet.readBoolean();  // limited crafting
        SpawnInfo spawn = readSpawnInfo(packet);
        packet.readBoolean();  // online mode
        boolean enforcesSecureChat = packet.readBoolean();
        chat.enforcesSecureChat(enforcesSecureChat);
        events.add(new WorldChange(() -> {
            world.reset(spawn.type.minSection(), spawn.type.sections());
            entities.clear();
        }));
        decoder = new ChunkDecoder(spawn.type.minSection(), spawn.type.sections(), version.blocks().stateCount(),
                registries.size("worldgen/biome"));
        return new JoinGame(entityId, hardcore, spawn.dimension, spawn.type, spawn.gameMode, spawn.previousGameMode,
                viewDistance, simulationDistance, reducedDebugInfo, spawn.flat, spawn.seaLevel, enforcesSecureChat);
    }

    private Respawn readRespawn(PacketBuffer packet) throws IOException {
        SpawnInfo spawn = readSpawnInfo(packet);
        int keep = packet.readByte();
        events.add(new WorldChange(() -> {
            world.reset(spawn.type.minSection(), spawn.type.sections());
            entities.clear();
        }));
        decoder = new ChunkDecoder(spawn.type.minSection(), spawn.type.sections(), version.blocks().stateCount(),
                registries.size("worldgen/biome"));
        return new Respawn(spawn.dimension, spawn.type, spawn.gameMode, spawn.previousGameMode, spawn.flat, keep);
    }

    private record SpawnInfo(ServerRegistries.DimensionType type, String dimension, int gameMode,
                             int previousGameMode, boolean flat, int seaLevel) {
    }

    /** 26.3 {@code CommonPlayerSpawnInfo}. */
    private SpawnInfo readSpawnInfo(PacketBuffer packet) throws IOException {
        ServerRegistries.DimensionType type = registries.dimensionType(packet.readVarInt());
        String dimension = ServerRegistries.shorten(packet.readString());
        packet.readLong();  // hashed seed
        int gameMode = packet.readVarInt();
        int previousGameMode = packet.readVarInt() - 1;  // optional var int: 0 none, else id + 1
        packet.readBoolean();  // debug world
        boolean flat = packet.readBoolean();
        if (packet.readBoolean()) {  // last death location
            packet.readString();
            packet.readLong();
        }
        packet.readVarInt();  // portal cooldown
        int seaLevel = packet.readVarInt();
        return new SpawnInfo(type, dimension, gameMode, previousGameMode, flat, seaLevel);
    }

    private void readLightUpdate(PacketBuffer packet) throws IOException {
        int x = packet.readVarInt();
        int z = packet.readVarInt();
        ChunkDecoder lightDecoder = decoder;
        PacketBuffer light = PacketBuffer.wrap(packet.copyRemaining());
        events.add(new WorldChange(() -> {
            synchronized (world) {
                ChunkColumn column = world.column(x, z);
                if (column != null) {
                    lightDecoder.readLight(light, column);
                }
            }
        }));
    }

    private void readSectionUpdate(PacketBuffer packet) throws IOException {
        long section = packet.readLong();
        int baseX = (int) (section >> 42) << 4;
        int baseY = (int) (section << 44 >> 44) << 4;
        int baseZ = (int) (section << 22 >> 42) << 4;
        int count = packet.readVarInt();
        if (count < 0 || count > MAX_SECTION_UPDATES) {
            throw new IOException("Section update of " + count + " blocks.");
        }
        for (int index = 0; index < count; index++) {
            long change = packet.readVarLong();
            int state = state((int) (change >>> 12));
            int relative = (int) (change & 0xFFF);
            int x = baseX + (relative >>> 8 & 15);
            int y = baseY + (relative & 15);
            int z = baseZ + (relative >>> 4 & 15);
            events.add(new WorldChange(() -> world.setState(x, y, z, state)));
            events.add(new BlockChanged(x, y, z, state));
        }
    }

    private int state(int state) throws IOException {
        if (state < 0 || state >= version.blocks().stateCount()) {
            throw new IOException("Block state " + state + " out of range " + version.blocks().stateCount() + ".");
        }
        return state;
    }

    /** 26.x packs a block position as x (26 bits) << 38 | z (26) << 12 | y (12), signed (1.8 put y in the middle). */
    static int blockX(long packed) {
        return (int) (packed >> 38);
    }

    static int blockY(long packed) {
        return (int) (packed << 52 >> 52);
    }

    static int blockZ(long packed) {
        return (int) (packed << 26 >> 38);
    }
}
