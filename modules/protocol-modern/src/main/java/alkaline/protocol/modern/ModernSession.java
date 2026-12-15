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

    /** One world clock's synced state (26.3 {@code ClockNetworkState}): total ticks, partial tick and rate. */
    public record ClockState(long totalTicks, float partialTick, float rate) {
    }

    /** Game time in ticks and any synced world clocks (by {@code world_clock} registry id). */
    public record Time(long gameTime, Map<Integer, ClockState> clocks) implements Event {
    }

    /** Block Changed Ack: server acknowledged predicted block actions up through {@code sequence}. */
    public record BlockChangedAck(int sequence) implements Event {
    }

    /** Block Destruction: {@code breakerId} broke block at (x, y, z) to stage 0..9 (outside 0..9 clears it). */
    public record BlockDestruction(int breakerId, int x, int y, int z, int stage) implements Event {
    }

    /** Set Passengers: entities riding {@code vehicleId}. */
    public record Passengers(int vehicleId, int[] passengerIds) implements Event {
    }

    /** Set Entity Link: {@code sourceId} leashed to {@code destId} (0 unlinks). */
    public record EntityLink(int sourceId, int destId) implements Event {
    }

    /** Take Item Entity: {@code collectorId} picked up {@code amount} of {@code itemId}. */
    public record TakeItem(int itemId, int collectorId, int amount) implements Event {
    }

    /** Open Sign Editor: open the sign at (x, y, z) on its front or back side. */
    public record OpenSignEditor(int x, int y, int z, boolean front) implements Event {
    }

    /** Player Combat Kill: the player died with {@code message}. */
    public record CombatKill(int playerId, Nbt message) implements Event {
    }

    /** Player Look At: face a world point (or an entity's feet/eyes when {@code entityId >= 0}). */
    public record LookAt(boolean fromEyes, double x, double y, double z, int entityId, boolean toEyes)
            implements Event {
    }

    /** Set Camera: spectate {@code entityId}. */
    public record Camera(int entityId) implements Event {
    }

    /** One command/chat completion entry. */
    public record Suggestion(String text, Nbt tooltip) {
    }

    /** Command Suggestions: completions for request {@code id} replacing {@code [start, start + length)}. */
    public record CommandSuggestions(int id, int start, int length, java.util.List<Suggestion> suggestions)
            implements Event {
    }

    /** One map decoration marker (26.3 {@code MapDecoration}). */
    public record MapDecoration(int type, byte x, byte y, byte rotation, Nbt name) {
    }

    /** A rectangular map pixel update (26.3 {@code MapPatch}). */
    public record MapPatch(int startX, int startY, int width, int height, byte[] colors) {
    }

    /** Map Item Data (26.3 {@code ClientboundMapItemDataPacket}). */
    public record MapData(int mapId, byte scale, boolean locked, java.util.List<MapDecoration> decorations,
                          MapPatch patch) implements Event {
    }

    /** Explode visual/audio payload (26.3 {@code ClientboundExplodePacket}); knockback also emits {@link Knockback}. */
    public record Exploded(double x, double y, double z, float radius, int blockCount,
                           String particle, ModernEffects.ParticleOptions particleOptions,
                           String sound, float soundRange, boolean playSound) implements Event {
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

    /** The local player's living entity flags (Set Entity Data index 8): 1 using item, 2 off hand, 4 riptide. */
    public record LivingFlags(int flags) implements Event {
    }

    /** The local player's frozen tick count (Set Entity Data index 7). */
    public record TicksFrozen(int ticks) implements Event {
    }

    /** The local player's air supply in ticks (Set Entity Data index 1). */
    public record AirSupply(int air) implements Event {
    }

    /** The local player's absorption hearts (Set Entity Data index 17). */
    public record Absorption(float absorption) implements Event {
    }

    /** Resource Pack Pop: remove one server pack by id, or all when {@code id} is null. */
    public record ResourcePackPop(UUID id) implements Event {
    }

    /** Merchant Offers arrived for the open villager container (stored in {@link #inventory()}). */
    public record MerchantOffers(int containerId) implements Event {
    }

    /** Mount Screen Open: horse/llama/donkey inventory opened (stored in {@link #inventory()}). */
    public record MountScreenOpened(int containerId, int columns, int entityId) implements Event {
    }

    /** Server-initiated transfer to another server, carrying stored cookies for it. */
    public record Transfer(String host, int port, Map<String, byte[]> cookies) implements Event {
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

    /** Border warning distance or delay changed. */
    public record BorderWarning(int blocks, int seconds) implements Event {
        public void applyTo(ModernWorldBorder border) {
            if (blocks >= 0) {
                border.setWarningBlocks(blocks);
            }
            if (seconds >= 0) {
                border.setWarningTime(seconds);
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

    /** Events framed between two {@code bundle_delimiter} packets, drained atomically without interruption. */
    private record Bundled(java.util.List<Event> events) implements Event {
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
    private int carriedSlot;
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
    /** Open {@code bundle_delimiter} accumulator on the reader thread; null outside a bundle. */
    private java.util.List<Event> bundle;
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
        return connect(version, host, port, hostAsTyped, username, profileId, session, policy, options, Map.of());
    }

    public static ModernSession connect(VersionData version, String host, int port, String hostAsTyped,
                                        String username, UUID profileId, Login.SessionJoin session,
                                        ServerPolicy policy, ClientOptions options,
                                        Map<String, byte[]> initialCookies) throws IOException {
        if (version.family() != Family.MODERN) {
            throw new IllegalArgumentException(version.id() + " is not a modern-family release.");
        }
        Connection connection = Connection.open(host, port, 10_000);
        ModernSession result = new ModernSession(connection, version, policy, options);
        if (initialCookies != null && !initialCookies.isEmpty()) {
            synchronized (result.cookies) {
                for (Map.Entry<String, byte[]> entry : initialCookies.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        result.cookies.put(entry.getKey(), entry.getValue().clone());
                    }
                }
            }
        }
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

    /** The local player's entity id from Login, or {@link Integer#MIN_VALUE} before Login. */
    public int playerEntityId() {
        return playerEntityId;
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
            drainOne(event, sink);
        }
    }

    private void drainOne(Event event, Consumer<Event> sink) {
        if (event instanceof Bundled(java.util.List<Event> inner)) {
            for (Event item : inner) {
                drainOne(item, sink);
            }
            return;
        }
        if (event instanceof WorldChange change) {
            try {
                change.change().apply();
            } catch (IOException | RuntimeException failure) {
                sink.accept(new Unreadable("world change", String.valueOf(failure.getMessage())));
            }
            return;
        }
        if (event instanceof BlockEntityUpdate(ChunkColumn.BlockEntity update)) {
            if (world.updateBlockEntity(update)) {
                sink.accept(new BlockEntityChanged(update.x(), update.y(), update.z(),
                        blockEntityTypes.name(update.type())));
            }
            return;
        }
        if (event instanceof Ping ping) {
            try {
                sendPlay(ids.playPong, new PacketBuffer().writeInt(ping.id()));
                pongs++;
            } catch (IOException failure) {
                // the reader thread reports the lost connection as Disconnected
            }
            return;
        }
        sink.accept(event);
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

    /**
     * Reports a tick's movement while riding a vehicle (26.3/26.4 {@code LocalPlayer.sendChanges} passenger branch).
     * Game thread only.
     */
    public void sendRidingMovement(ModernMovement movement, boolean authoritativeVehicle, double vehicleX,
                                   double vehicleY, double vehicleZ, float vehicleYaw, float vehiclePitch,
                                   boolean vehicleOnGround) throws IOException {
        movementSync.sendRiding(movement, authoritativeVehicle, vehicleX, vehicleY, vehicleZ, vehicleYaw, vehiclePitch,
                vehicleOnGround);
    }

    /** Resets movement-sync state on JoinGame, Respawn or Reconfigured. Game thread only. */
    public void resetMovementSync(boolean keepEntityData) {
        movementSync.reset(keepEntityData);
    }

    /** Resets the tracked server-side carried hotbar slot on JoinGame or Reconfigured. Game thread only. */
    public void resetCarriedSlot() {
        carriedSlot = 0;
    }

    /** Move Vehicle (26.3/26.4 {@code ServerboundMoveVehiclePacket}: {@code PositionAndRotation} + {@code onGround}). */
    public void sendMoveVehicle(double x, double y, double z, float yaw, float pitch, boolean onGround)
            throws IOException {
        if (ids.playMoveVehicle >= 0) {
            sendPlay(ids.playMoveVehicle, new PacketBuffer().writeDouble(x).writeDouble(y).writeDouble(z)
                    .writeFloat(yaw).writeFloat(pitch).writeBoolean(onGround));
        }
    }

    /** Paddle Boat (26.3/26.4 {@code ServerboundPaddleBoatPacket}). */
    public void sendPaddleBoat(boolean left, boolean right) throws IOException {
        if (ids.playPaddleBoat >= 0) {
            sendPlay(ids.playPaddleBoat, new PacketBuffer().writeBoolean(left).writeBoolean(right));
        }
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

    /**
     * Sends {@code SetCarriedItem} only if the selected hotbar slot differs from the last slot sent
     * (26.3/26.4 {@code MultiPlayerGameMode.ensureHasSentCarriedItem}). Avoids duplicate slot packets.
     */
    public void ensureCarriedItemSent() throws IOException {
        int slot = inventory.heldSlot();
        if (slot != carriedSlot) {
            carriedSlot = slot;
            sendPlay(ids.playSetCarriedItem, new PacketBuffer().writeShort(slot));
        }
    }

    /** Selects a hotbar slot, 0..8, sending {@code SetCarriedItem} if it differs from the last sent slot. */
    public void selectHotbar(int slot) throws IOException {
        int wrapped = Math.floorMod(slot, 9);
        inventory.setHeldSlot(wrapped);
        ensureCarriedItemSent();
    }

    /** 26.3 {@code InteractionHand}: main hand 0, off hand 1. */
    public static final int HAND_MAIN = 0;
    public static final int HAND_OFF = 1;

    /** 26.3 {@code ServerboundPlayerActionPacket.Action} ordinals (26.4 inserts CANCEL_USE_ITEM at 7). */
    public static final int ACTION_START_DESTROY_BLOCK = 0;
    public static final int ACTION_CHANGE_DESTROY_DIRECTION = 1;
    public static final int ACTION_ABORT_DESTROY_BLOCK = 2;
    public static final int ACTION_STOP_DESTROY_BLOCK = 3;
    public static final int ACTION_DROP_ALL_ITEMS = 4;
    public static final int ACTION_DROP_ITEM = 5;
    public static final int ACTION_RELEASE_USE_ITEM = 6;
    public static final int ACTION_CANCEL_USE_ITEM_778 = 7;
    public static final int ACTION_SWAP_ITEM_WITH_OFFHAND = 7;
    public static final int ACTION_STAB = 8;

    /** Swaps the held item with the offhand (Action 7 in 26.3, 8 in 26.4). */
    public void swapOffhand() throws IOException {
        playerAction(version.protocol() >= 778 ? 8 : ACTION_SWAP_ITEM_WITH_OFFHAND);
    }

    /** Drops the held item: one, or the whole stack (Player Action 5 or 4). */
    public void dropHeld(boolean wholeStack) throws IOException {
        playerAction(wholeStack ? ACTION_DROP_ALL_ITEMS : ACTION_DROP_ITEM);
    }

    /** Releases a held right-click use item: bow, shield, food, spear charge (Player Action 6). */
    public void releaseUseItem() throws IOException {
        playerAction(ACTION_RELEASE_USE_ITEM);
    }

    /** Cancels an active item use without triggering release effects (Action 7 in 26.4, release in 26.3). */
    public void cancelUseItem() throws IOException {
        playerAction(version.protocol() >= 778 ? ACTION_CANCEL_USE_ITEM_778 : ACTION_RELEASE_USE_ITEM);
    }

    /** Spear jab / piercing weapon attack (Action 8 in 26.3, 9 in 26.4). */
    public void sendStab() throws IOException {
        playerAction(version.protocol() >= 778 ? 9 : ACTION_STAB);
    }

    /** Player Action with block position, face direction (0..5) and prediction sequence. */
    public void sendPlayerAction(int action, int x, int y, int z, int direction, int sequence) throws IOException {
        sendPlay(ids.playPlayerAction, new PacketBuffer().writeVarInt(action).writeLong(packBlockPos(x, y, z))
                .writeByte(direction).writeVarInt(sequence));
    }

    /** Attacks an entity (26.3 {@code ServerboundAttackPacket}). */
    public void sendAttack(int entityId) throws IOException {
        sendPlay(ids.playAttack, new PacketBuffer().writeVarInt(entityId));
    }

    /**
     * Interacts with an entity (26.3 {@code ServerboundInteractPacket}): {@code relX/Y/Z} is the hit point
     * relative to the entity's feet, packed as {@code LpVec3}.
     */
    public void sendInteract(int entityId, int hand, double relX, double relY, double relZ, boolean secondaryAction)
            throws IOException {
        PacketBuffer body = new PacketBuffer().writeVarInt(entityId).writeVarInt(hand);
        writeLpVec3(body, relX, relY, relZ);
        body.writeBoolean(secondaryAction);
        sendPlay(ids.playInteract, body);
    }

    /** Swings/punches air or plays the punch packet (26.3 {@code ServerboundPunchPacket}, empty payload). */
    public void sendPunch() throws IOException {
        sendPlay(ids.playPunch, null);
    }

    /**
     * Uses an item on a block (26.3 {@code ServerboundUseItemOnPacket} with {@code BlockHitResult.STREAM_CODEC}).
     */
    public void sendUseItemOn(int hand, int x, int y, int z, int direction, float clickX, float clickY, float clickZ,
                              boolean inside, boolean worldBorderHit, int sequence) throws IOException {
        sendPlay(ids.playUseItemOn, new PacketBuffer().writeVarInt(hand).writeLong(packBlockPos(x, y, z))
                .writeVarInt(direction).writeFloat(clickX).writeFloat(clickY).writeFloat(clickZ)
                .writeBoolean(inside).writeBoolean(worldBorderHit).writeVarInt(sequence));
    }

    /** Uses an item in air (26.3 {@code ServerboundUseItemPacket}). */
    public void sendUseItem(int hand, int sequence, float yaw, float pitch) throws IOException {
        sendPlay(ids.playUseItem, new PacketBuffer().writeVarInt(hand).writeVarInt(sequence)
                .writeFloat(yaw).writeFloat(pitch));
    }

    /** Sign Update (26.3 {@code ServerboundSignUpdatePacket}): position, 4 lines, SignTextSlot (0 BACK, 1 FRONT). */
    public void sendSignUpdate(int x, int y, int z, boolean front, String[] lines) throws IOException {
        if (ids.playSignUpdate < 0) {
            return;
        }
        PacketBuffer body = new PacketBuffer().writeLong(packBlockPos(x, y, z));
        for (int i = 0; i < 4; i++) {
            body.writeString(lines != null && i < lines.length && lines[i] != null ? lines[i] : "");
        }
        body.writeVarInt(front ? 1 : 0);
        sendPlay(ids.playSignUpdate, body);
    }

    /** Requests tab completions for a command or chat prefix (26.3 {@code ServerboundCommandSuggestionPacket}). */
    public void sendCommandSuggestion(int id, String command) throws IOException {
        if (ids.playCommandSuggestion >= 0) {
            sendPlay(ids.playCommandSuggestion, new PacketBuffer().writeVarInt(id).writeString(command));
        }
    }

    /** Clicks a container button (enchantment table, stonecutter, lectern, loom). */
    public void sendContainerButtonClick(int containerId, int buttonId) throws IOException {
        if (ids.playContainerButtonClick >= 0) {
            sendPlay(ids.playContainerButtonClick, new PacketBuffer().writeVarInt(containerId).writeVarInt(buttonId));
        }
    }

    /** Renames an item in an anvil (26.3 {@code ServerboundRenameItemPacket}). */
    public void sendRenameItem(String name) throws IOException {
        if (ids.playRenameItem >= 0) {
            sendPlay(ids.playRenameItem, new PacketBuffer().writeString(name));
        }
    }

    /** Selects a villager trade (26.3 {@code ServerboundSelectTradePacket}). */
    public void sendSelectTrade(int tradeIndex) throws IOException {
        if (ids.playSelectTrade >= 0) {
            sendPlay(ids.playSelectTrade, new PacketBuffer().writeVarInt(tradeIndex));
        }
    }

    /** Configures a beacon's primary and secondary mob effects (null for none). */
    public void sendSetBeacon(Integer primaryEffectId, Integer secondaryEffectId) throws IOException {
        if (ids.playSetBeacon < 0) {
            return;
        }
        PacketBuffer body = new PacketBuffer();
        body.writeBoolean(primaryEffectId != null);
        if (primaryEffectId != null) {
            body.writeVarInt(primaryEffectId);
        }
        body.writeBoolean(secondaryEffectId != null);
        if (secondaryEffectId != null) {
            body.writeVarInt(secondaryEffectId);
        }
        sendPlay(ids.playSetBeacon, body);
    }

    /** Middle-click pick block (26.3 {@code ServerboundPickItemFromBlockPacket}). */
    public void sendPickItemFromBlock(int x, int y, int z, boolean includeData) throws IOException {
        if (ids.playPickItemFromBlock >= 0) {
            sendPlay(ids.playPickItemFromBlock, new PacketBuffer().writeLong(packBlockPos(x, y, z))
                    .writeBoolean(includeData));
        }
    }

    /** Middle-click pick entity (26.3 {@code ServerboundPickItemFromEntityPacket}). */
    public void sendPickItemFromEntity(int entityId, boolean includeData) throws IOException {
        if (ids.playPickItemFromEntity >= 0) {
            sendPlay(ids.playPickItemFromEntity, new PacketBuffer().writeVarInt(entityId).writeBoolean(includeData));
        }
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
        boolean v778 = version.protocol() >= 778;
        ConfigurationPhase phase = new ConfigurationPhase(connection, ids, registries, policy, cookies, v778);
        phase.run(first, options);
        brand = phase.brand();
        features = phase.features();
        decoder = new ChunkDecoder(version.minSectionY(), version.maxSectionY() - version.minSectionY() + 1,
                version.blocks().stateCount(), registries.size("worldgen/biome"), v778);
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
            emit(new Transfer(transfer.host(), transfer.port(), transfer.cookies()));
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

    /** Enqueues one event, or appends it to the active {@code bundle_delimiter} batch. Reader thread only. */
    private void emit(Event event) {
        if (bundle != null) {
            bundle.add(event);
        } else {
            events.add(event);
        }
    }

    /** Handles one play packet; returns a disconnect reason when the session ends. */
    private String handle(int id, PacketBuffer packet) throws IOException {
        if (id == ids.playBundleDelimiter && id >= 0) {
            if (bundle == null) {
                bundle = new java.util.ArrayList<>();
            } else {
                java.util.List<Event> finished = bundle;
                bundle = null;
                if (!finished.isEmpty()) {
                    events.add(new Bundled(finished));
                }
            }
            return null;
        }
        if (id == ids.playKeepAlive) {
            connection.send(ids.playKeepAliveOut, new PacketBuffer().writeLong(packet.readLong()));
        } else if (id == ids.playPing) {
            emit(new Ping(packet.readInt()));
        } else if (id == ids.playLevelChunk) {
            ChunkColumn column = decoder.readChunk(packet);
            emit(new WorldChange(() -> world.put(column)));
            emit(new ChunkLoaded(column.x(), column.z()));
        } else if (id == ids.playChunksBiomes && id >= 0) {
            readChunksBiomes(packet);
        } else if (id == ids.playChunkBatchStart) {
            batchStart = System.nanoTime();
        } else if (id == ids.playChunkBatchFinished) {
            connection.send(ids.playChunkBatchReceived, new PacketBuffer().writeFloat(batchFinished(packet.readVarInt())));
        } else if (id == ids.playForgetChunk) {
            long packed = packet.readLong();
            int x = (int) packed;
            int z = (int) (packed >> 32);
            emit(new WorldChange(() -> world.remove(x, z)));
            emit(new ChunkUnloaded(x, z));
        } else if (id == ids.playLightUpdate) {
            readLightUpdate(packet);
        } else if (id == ids.playBlockUpdate) {
            long position = packet.readLong();
            int state = state(packet.readVarInt());
            int x = blockX(position);
            int y = blockY(position);
            int z = blockZ(position);
            emit(new WorldChange(() -> world.setState(x, y, z, state)));
            emit(new BlockChanged(x, y, z, state));
        } else if (id == ids.playSectionBlocksUpdate) {
            readSectionUpdate(packet);
        } else if (id == ids.playBlockChangedAck) {
            emit(new BlockChangedAck(packet.readVarInt()));
        } else if (id == ids.playBlockDestruction) {
            int breaker = packet.readVarInt();
            long position = packet.readLong();
            emit(new BlockDestruction(breaker, blockX(position), blockY(position), blockZ(position),
                    packet.readUnsignedByte()));
        } else if (id == ids.playPlayerPosition) {
            emit(new Teleport(packet.readVarInt(), packet.readDouble(), packet.readDouble(),
                    packet.readDouble(), packet.readDouble(), packet.readDouble(), packet.readDouble(),
                    packet.readFloat(), packet.readFloat(), packet.readInt()));
        } else if (id == ids.playPlayerRotation && id >= 0) {
            emit(new Rotate(packet.readFloat(), packet.readBoolean(), packet.readFloat(),
                    packet.readBoolean()));
        } else if (id == ids.playLogin) {
            emit(readLogin(packet));
        } else if (id == ids.playRespawn) {
            emit(readRespawn(packet));
        } else if (id == ids.playSetHealth) {
            emit(new Health(packet.readFloat(), packet.readVarInt(), packet.readFloat()));
        } else if (id == ids.playGameEvent) {
            emit(new GameEvent(packet.readUnsignedByte(), packet.readFloat()));
        } else if (id == ids.playSystemChat) {
            Nbt component = packet.readUnnamedNbt();
            emit(new SystemChat(Text.plain(component), component, packet.readBoolean()));
        } else if (id == ids.playDefaultSpawn && id >= 0) {
            String dimension = ServerRegistries.shorten(packet.readString());
            long position = packet.readLong();
            emit(new SpawnPosition(dimension, blockX(position), blockY(position), blockZ(position),
                    packet.readFloat(), packet.readFloat()));
        } else if (id == ids.playSetChunkCacheCenter && id >= 0) {
            emit(new ChunkCenter(packet.readVarInt(), packet.readVarInt()));
        } else if (id == ids.playSetTime && id >= 0) {
            emit(readTime(packet));
        } else if (id == ids.playUpdateTags) {
            PacketBuffer tags = PacketBuffer.wrap(packet.copyRemaining());
            emit(new WorldChange(() -> ConfigurationPhase.readTags(tags, registries)));
        } else if (id == ids.playStartConfiguration) {
            bundle = null;
            playing = false;
            connection.send(ids.playConfigurationAcknowledged, null);
            configure(false);
            emit(new Reconfigured(brand));
        } else if (id == ids.playDisconnect) {
            return Text.plain(packet.readUnnamedNbt());
        } else if (id == ids.playCustomPayload) {
            if (packet.readString().equals("minecraft:brand")) {
                brand = packet.readString();
            }
        } else if (id == ids.playResourcePackPush && id >= 0) {
            ConfigurationPhase.answerResourcePack(connection, ids.playResourcePackOut, packet, policy);
        } else if (id == ids.playResourcePackPop && id >= 0) {
            UUID packId = packet.readBoolean() ? packet.readUuid() : null;
            policy.resourcePackPop(packId);
            emit(new ResourcePackPop(packId));
        } else if (id == ids.playCookieRequest && id >= 0) {
            ModernLogin.answerCookie(connection, ids.playCookieResponse, packet.readString(), cookies);
        } else if (id == ids.playStoreCookie && id >= 0) {
            ConfigurationPhase.storeCookie(packet, cookies);
        } else if (id == ids.playTransfer && id >= 0) {
            String host = packet.readString();
            int port = packet.readVarInt();
            if (version.protocol() >= 778) {
                ConfigurationPhase.skipTransferProperties(packet);
            }
            Map<String, byte[]> snapshot = snapshotCookies();
            emit(new Transfer(host, port, snapshot));
            return "Transferred to " + host + ":" + port;
        } else if (id == ids.playPlayerChat) {
            ModernChat.Line line = chat.readPlayerChat(packet);
            emit(new PlayerChat(line.sender(), line.senderName(), line.text(), line.signed()));
        } else if (id == ids.playDisguisedChat) {
            ModernChat.Line line = chat.readDisguisedChat(packet);
            emit(new PlayerChat(null, line.senderName(), line.text(), false));
        } else if (id == ids.playHeldSlot) {
            int slot = packet.readVarInt();
            emit(new WorldChange(() -> inventory.setHeldSlot(slot)));
            emit(new HeldSlot(slot));
        } else if (id == ids.playOpenScreen) {
            int container = packet.readVarInt();
            int menu = packet.readVarInt();
            String title = Text.plain(packet.readUnnamedNbt());
            emit(new WorldChange(() -> inventory.open(container, menu, title)));
            emit(new ContainerOpened(container, menu, title));
        } else if (id == ids.playMountScreenOpen && id >= 0) {
            int container = packet.readVarInt();
            int columns = packet.readVarInt();
            int entity = packet.readInt();
            emit(new WorldChange(() -> inventory.openMount(container, columns, entity)));
            emit(new MountScreenOpened(container, columns, entity));
        } else if (id == ids.playMerchantOffers && id >= 0) {
            readMerchantOffers(packet);
        } else if (id == ids.playContainerClose) {
            int container = packet.readVarInt();
            emit(new WorldChange(() -> inventory.close(container)));
            emit(new ContainerClosed(container));
        } else if (id == ids.playContainerData) {
            int container = packet.readVarInt();
            int property = packet.readShort();
            int value = packet.readShort();
            emit(new WorldChange(() -> inventory.setData(container, property, value)));
        } else if (id == ids.playUpdateAttributes) {
            readAttributes(packet);
        } else if (id == ids.playSetEntityMotion) {
            if (packet.readVarInt() == playerEntityId) {
                double[] motion = readLpVec3(packet);
                emit(new Motion(motion[0], motion[1], motion[2]));
            }
        } else if (id == ids.playAddEntityMotion && id >= 0) {
            if (packet.readVarInt() == playerEntityId) {
                double[] impulse = readLpVec3(packet);
                emit(new Knockback(impulse[0], impulse[1], impulse[2]));
            }
        } else if (id == ids.playExplode) {
            readExplode(packet);
        } else if (id == ids.playPlayerAbilities) {
            int flags = packet.readByte();
            emit(new Abilities((flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0,
                    packet.readFloat(), packet.readFloat()));
        } else if (id == ids.playUpdateMobEffect) {
            if (packet.readVarInt() == playerEntityId) {
                int effect = packet.readVarInt();
                int amplifier = packet.readVarInt();
                emit(new Effect(effect, amplifier, packet.readVarInt()));
            }
        } else if (id == ids.playRemoveMobEffect) {
            if (packet.readVarInt() == playerEntityId) {
                emit(new Effect(packet.readVarInt(), -1, 0));
            }
        } else if (id == ids.playSetEntityData) {
            try {
                ModernEntities.Data data = ModernEntities.readData(packet, items, effects);
                if (data.id() == playerEntityId) {
                    if (data.flags() >= 0) {
                        emit(new SharedFlags(data.flags()));
                    }
                    if (data.livingFlags() >= 0) {
                        emit(new LivingFlags(data.livingFlags()));
                    }
                    if (data.airSupply() >= 0) {
                        emit(new AirSupply(data.airSupply()));
                    }
                    if (data.ticksFrozen() >= 0) {
                        emit(new TicksFrozen(data.ticksFrozen()));
                    }
                    if (!Float.isNaN(data.absorption())) {
                        emit(new Absorption(data.absorption()));
                    }
                } else if (data.hasRemoteFields()) {
                    entityChange(data);
                }
            } catch (IOException failure) {
                emit(new Unreadable("set_entity_data", failure.getMessage()));
            }
        } else if (id == ids.playAddEntity) {
            ModernEntities.Added added = ModernEntities.readAdd(packet);
            entityChange(added);
            emit(new EntityAdded(added.id(), added.type()));
        } else if (id == ids.playRemoveEntities) {
            ModernEntities.Removed removed = ModernEntities.readRemove(packet);
            entityChange(removed);
            emit(new EntitiesRemoved(removed.ids()));
        } else if (id == ids.playMoveEntityPos) {
            entityChange(ModernEntities.readMove(packet, true, false, version.protocol() >= 778));
        } else if (id == ids.playMoveEntityPosRot) {
            entityChange(ModernEntities.readMove(packet, true, true, version.protocol() >= 778));
        } else if (id == ids.playMoveEntityRot) {
            entityChange(ModernEntities.readMove(packet, false, true, version.protocol() >= 778));
        } else if (id == ids.playEntityPositionSync) {
            entityChange(ModernEntities.readPositionSync(packet, version.protocol() >= 778));
        } else if (id == ids.playTeleportEntity) {
            entityChange(ModernEntities.readTeleport(packet));
        } else if (id == ids.playRotateHead) {
            entityChange(ModernEntities.readHeadRotation(packet));
        } else if (id == ids.playSetPassengers) {
            int vehicle = packet.readVarInt();
            int count = ConfigurationPhase.count(packet);
            int[] passengers = new int[count];
            for (int index = 0; index < count; index++) {
                passengers[index] = packet.readVarInt();
            }
            entityChange(tracker -> tracker.passengers(vehicle, passengers));
            emit(new Passengers(vehicle, passengers));
        } else if (id == ids.playSetEntityLink && id >= 0) {
            emit(new EntityLink(packet.readInt(), packet.readInt()));
        } else if (id == ids.playTakeItemEntity && id >= 0) {
            emit(new TakeItem(packet.readVarInt(), packet.readVarInt(), packet.readVarInt()));
        } else if (id == ids.playOpenSignEditor && id >= 0) {
            long pos = packet.readLong();
            boolean front = packet.readVarInt() != 0;  // SignTextSlot: 0 BACK, 1 FRONT
            emit(new OpenSignEditor(blockX(pos), blockY(pos), blockZ(pos), front));
        } else if (id == ids.playPlayerCombatKill && id >= 0) {
            emit(new CombatKill(packet.readVarInt(), packet.readUnnamedNbt()));
        } else if (id == ids.playPlayerLookAt && id >= 0) {
            boolean fromEyes = packet.readVarInt() == 1;
            double x = packet.readDouble();
            double y = packet.readDouble();
            double z = packet.readDouble();
            boolean atEntity = packet.readBoolean();
            int entity = atEntity ? packet.readVarInt() : -1;
            boolean toEyes = atEntity && packet.readVarInt() == 1;
            emit(new LookAt(fromEyes, x, y, z, entity, toEyes));
        } else if (id == ids.playSetCamera && id >= 0) {
            emit(new Camera(packet.readVarInt()));
        } else if (id == ids.playCommandSuggestions && id >= 0) {
            emit(readCommandSuggestions(packet));
        } else if (id == ids.playMapItemData && id >= 0) {
            emit(readMapData(packet));
        } else if (id == ids.playSetEquipment) {
            try {
                Equipment eq = readEquipment(packet);
                entityChange(tracker -> tracker.equipment(eq.entityId(), eq.slots(), eq.stacks()));
                emit(eq);
            } catch (IOException failure) {
                // Framed on its own: an item the port cannot decode skips this packet only.
                emit(new Unreadable("set_equipment", failure.getMessage()));
            }
        } else if (id == ids.playSwingAnimation) {
            int entity = packet.readVarInt();
            int hand = packet.readVarInt();
            int type = packet.readVarInt();
            int duration = packet.readVarInt();
            entityChange(tracker -> tracker.swing(entity, duration));
            emit(new Swing(entity, hand, type, duration));
        } else if (id == ids.playAnimate) {
            emit(new Animate(packet.readVarInt(), packet.readUnsignedByte()));
        } else if (id == ids.playEntityEvent) {
            emit(new EntityEvent(packet.readInt(), packet.readByte()));
        } else if (id == ids.playHurtAnimation) {
            int entity = packet.readVarInt();
            float yaw = packet.readFloat();
            entityChange(tracker -> tracker.hurt(entity));
            emit(new HurtAnimation(entity, yaw));
        } else if (id == ids.playDamageEvent) {
            int entity = packet.readVarInt();
            int type = packet.readVarInt();
            int cause = packet.readVarInt() - 1;
            int direct = packet.readVarInt() - 1;
            double[] position = packet.readBoolean()
                    ? new double[]{packet.readDouble(), packet.readDouble(), packet.readDouble()} : null;
            entityChange(tracker -> tracker.hurt(entity));
            emit(new Damage(entity, type, cause, direct, position));
        } else if (id == ids.playPlayerInfoUpdate) {
            emit(ModernHud.readPlayerInfo(packet));
        } else if (id == ids.playPlayerInfoRemove) {
            emit(ModernHud.readPlayerInfoRemove(packet));
        } else if (id == ids.playSetObjective) {
            emit(hud.readObjective(packet));
        } else if (id == ids.playSetScore) {
            emit(hud.readScore(packet));
        } else if (id == ids.playResetScore) {
            emit(new ScoreReset(packet.readString(), packet.readBoolean() ? packet.readString() : null));
        } else if (id == ids.playSetDisplayObjective) {
            int slot = packet.readVarInt();
            String objective = packet.readString();
            emit(new DisplayObjective(slot, objective.isEmpty() ? null : objective));
        } else if (id == ids.playSetPlayerTeam) {
            emit(ModernHud.readTeam(packet));
        } else if (id == ids.playSetTitleText) {
            emit(new Title(packet.readUnnamedNbt()));
        } else if (id == ids.playSetSubtitleText) {
            emit(new Subtitle(packet.readUnnamedNbt()));
        } else if (id == ids.playSetTitlesAnimation) {
            emit(new TitleTimes(packet.readInt(), packet.readInt(), packet.readInt()));
        } else if (id == ids.playClearTitles) {
            emit(new ClearTitles(packet.readBoolean()));
        } else if (id == ids.playSetActionBarText) {
            emit(new ActionBar(packet.readUnnamedNbt()));
        } else if (id == ids.playTabList) {
            emit(new TabListText(packet.readUnnamedNbt(), packet.readUnnamedNbt()));
        } else if (id == ids.playSetExperience) {
            emit(new Experience(packet.readFloat(), packet.readVarInt(), packet.readVarInt()));
        } else if (id == ids.playCooldown) {
            emit(new Cooldown(packet.readString(), packet.readVarInt()));
        } else if (id == ids.playBossEvent) {
            emit(ModernHud.readBossEvent(packet));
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
            emit(new BlockEntityUpdate(update));
        } else if (id == ids.playSound) {
            emit(effects.readSound(packet));
        } else if (id == ids.playSoundEntity) {
            emit(effects.readEntitySound(packet));
        } else if (id == ids.playStopSound) {
            emit(ModernEffects.readStopSound(packet));
        } else if (id == ids.playLevelParticles) {
            try {
                emit(effects.readParticles(packet));
            } catch (IOException failure) {
                // Framed on its own: options the port misreads (an item component, a new type) skip this packet.
                emit(new Unreadable("level_particles", failure.getMessage()));
            }
        } else if (id == ids.playLevelEvent) {
            emit(ModernEffects.readLevelEvent(packet));
        } else if (id == ids.playBlockEvent) {
            emit(effects.readBlockEvent(packet));
        } else if (id == ids.playInitializeBorder) {
            double centerX = packet.readDouble();
            double centerZ = packet.readDouble();
            double oldSize = packet.readDouble();
            double newSize = packet.readDouble();
            long lerpTicks = packet.readVarLong();
            int maxSize = packet.readVarInt();
            int warningBlocks = packet.remaining() > 0 ? packet.readVarInt() : 5;
            int warningTime = packet.remaining() > 0 ? packet.readVarInt() : 15;
            emit(new Border(centerX, centerZ, oldSize, newSize, lerpTicks, maxSize));
            emit(new BorderWarning(warningBlocks, warningTime));
        } else if (id == ids.playSetBorderCenter) {
            emit(new Border(packet.readDouble(), packet.readDouble(), Double.NaN, Double.NaN, 0, 0));
        } else if (id == ids.playSetBorderLerpSize) {
            double oldSize = packet.readDouble();
            double newSize = packet.readDouble();
            emit(new Border(Double.NaN, Double.NaN, oldSize, newSize, packet.readVarLong(), 0));
        } else if (id == ids.playSetBorderSize) {
            double size = packet.readDouble();
            emit(new Border(Double.NaN, Double.NaN, size, size, 0, 0));
        } else if (id == ids.playSetBorderWarningDelay && id >= 0) {
            emit(new BorderWarning(-1, packet.readVarInt()));
        } else if (id == ids.playSetBorderWarningDistance && id >= 0) {
            emit(new BorderWarning(packet.readVarInt(), -1));
        } else if (id == ids.playContainerContent || id == ids.playContainerSlot || id == ids.playPlayerInventory
                || id == ids.playCursorItem) {
            readInventory(id, packet);
        }
        // Other play packets (advancements, recipes, dialogs...) are not decoded yet; their frames are skipped.
        return null;
    }

    /** Queues an entity packet for the game thread, in order with the world changes and pings around it. */
    private void entityChange(ModernEntities.Update update) {
        emit(new WorldChange(() -> update.applyTo(entities)));
    }

    /** ClientboundSetTimePacket: game time and a map of WorldClock holder id -> ClockNetworkState. */
    private static Time readTime(PacketBuffer packet) throws IOException {
        long gameTime = packet.readLong();
        int count = ConfigurationPhase.count(packet);
        Map<Integer, ClockState> clocks = count == 0 ? Map.of() : new java.util.LinkedHashMap<>(count);
        for (int index = 0; index < count; index++) {
            int clockId = packet.readVarInt();
            long totalTicks = packet.readVarLong();
            float partialTick = packet.readFloat();
            float rate = packet.readFloat();
            clocks.put(clockId, new ClockState(totalTicks, partialTick, rate));
        }
        return new Time(gameTime, count == 0 ? Map.of() : Map.copyOf(clocks));
    }

    /** ClientboundExplodePacket: center, radius, blockCount, (777: optional knockback), particle, sound, blockParticles. */
    private void readExplode(PacketBuffer packet) throws IOException {
        double x = packet.readDouble();
        double y = packet.readDouble();
        double z = packet.readDouble();
        float radius = packet.readFloat();
        int blockCount = packet.readInt();
        boolean v778 = version.protocol() >= 778;
        if (!v778 && packet.readBoolean()) {
            emit(new Knockback(packet.readDouble(), packet.readDouble(), packet.readDouble()));
        }
        try {
            ModernEffects.TypedParticle particle = !v778 || packet.readBoolean()
                    ? effects.readTypedParticle(packet) : null;
            String[] soundName = new String[1];
            float soundRange = !v778 || packet.readBoolean()
                    ? effects.readSoundEvent(packet, soundName) : Float.NaN;
            int weightedCount = ConfigurationPhase.count(packet);
            for (int index = 0; index < weightedCount; index++) {
                // Weighted<ExplosionParticleInfo>: ExplosionParticleInfo (particle, scaling, speed), weight
                effects.readTypedParticle(packet);
                packet.readFloat();
                packet.readFloat();
                packet.readVarInt();
            }
            boolean playSound = v778 ? soundName[0] != null : (packet.remaining() > 0 && packet.readBoolean());
            emit(new Exploded(x, y, z, radius, blockCount,
                    particle == null ? null : particle.particle(),
                    particle == null ? null : particle.options(),
                    soundName[0], soundRange, playSound));
        } catch (IOException failure) {
            // Knockback was already emitted; ignore unreadable explosion particle/sound extensions.
        }
    }

    private Map<String, byte[]> snapshotCookies() {
        Map<String, byte[]> copy = new HashMap<>();
        synchronized (cookies) {
            if (cookies.isEmpty()) {
                return Map.of();
            }
            for (Map.Entry<String, byte[]> entry : cookies.entrySet()) {
                copy.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().clone());
            }
        }
        return Map.copyOf(copy);
    }

    /** ClientboundCommandSuggestionsPacket: id, start, length, list of (text, optional tooltip). */
    private static CommandSuggestions readCommandSuggestions(PacketBuffer packet) throws IOException {
        int id = packet.readVarInt();
        int start = packet.readVarInt();
        int length = packet.readVarInt();
        int count = ConfigurationPhase.count(packet);
        java.util.List<Suggestion> list = new java.util.ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String text = packet.readString();
            Nbt tooltip = packet.readBoolean() ? packet.readUnnamedNbt() : null;
            list.add(new Suggestion(text, tooltip));
        }
        return new CommandSuggestions(id, start, length, java.util.List.copyOf(list));
    }

    /** ClientboundMapItemDataPacket: mapId, scale, locked, optional decorations, optional MapPatch. */
    private static MapData readMapData(PacketBuffer packet) throws IOException {
        int mapId = packet.readVarInt();
        byte scale = packet.readByte();
        boolean locked = packet.readBoolean();
        java.util.List<MapDecoration> decorations = null;
        if (packet.readBoolean()) {
            int count = ConfigurationPhase.count(packet);
            java.util.List<MapDecoration> list = new java.util.ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                int type = packet.readVarInt();
                byte x = packet.readByte();
                byte y = packet.readByte();
                byte rot = packet.readByte();
                Nbt name = packet.readBoolean() ? packet.readUnnamedNbt() : null;
                list.add(new MapDecoration(type, x, y, rot, name));
            }
            decorations = java.util.List.copyOf(list);
        }
        MapPatch patch = null;
        int width = packet.readUnsignedByte();
        if (width > 0) {
            int height = packet.readUnsignedByte();
            int startX = packet.readUnsignedByte();
            int startY = packet.readUnsignedByte();
            byte[] colors = packet.readByteArray(128 * 128);
            patch = new MapPatch(startX, startY, width, height, colors);
        }
        return new MapData(mapId, scale, locked, decorations, patch);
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
                ModernItemStack carried = items.readStack(packet);
                if (packet.remaining() != 0) {
                    throw new IOException(packet.remaining() + " bytes left after the items");
                }
                emit(new WorldChange(() -> inventory.setContent(container, state, stacks, carried)));
                emit(new InventoryChanged(container, -1));
            } else if (id == ids.playContainerSlot) {
                int container = packet.readVarInt();
                int state = packet.readVarInt();
                int slot = packet.readShort();
                ModernItemStack stack = items.readStack(packet);
                if (packet.remaining() != 0) {
                    throw new IOException(packet.remaining() + " bytes left after the items");
                }
                emit(new WorldChange(() -> inventory.setSlot(container, state, slot, stack)));
                emit(new InventoryChanged(container, slot));
            } else if (id == ids.playPlayerInventory) {
                int index = packet.readVarInt();
                ModernItemStack stack = items.readStack(packet);
                if (packet.remaining() != 0) {
                    throw new IOException(packet.remaining() + " bytes left after the items");
                }
                emit(new WorldChange(() -> inventory.setInventorySlot(index, stack)));
                emit(new InventoryChanged(ModernInventory.PLAYER_MENU, -1));
            } else {
                ModernItemStack carried = items.readStack(packet);
                if (packet.remaining() != 0) {
                    throw new IOException(packet.remaining() + " bytes left after the items");
                }
                emit(new WorldChange(() -> inventory.setCarried(carried)));
            }
        } catch (IOException failure) {
            emit(new Unreadable(ids.playContainerContent == id ? "container_set_content"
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
            emit(new Attributes(snapshots));
            return;
        }
        for (ModernAttributes.Snapshot snapshot : snapshots) {
            if (snapshot.attribute().equals(ModernAttributes.SCALE)) {
                double scale = ModernAttributes.scale(snapshot);
                entityChange(entities -> entities.scale(entityId, scale));
            } else if (snapshot.attribute().equals("max_health")) {
                double max = ModernAttributes.compute(snapshot);
                entityChange(entities -> entities.maxHealth(entityId, (float) max));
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

    /** 26.3 {@code LpVec3.write}: inverse of {@link #readLpVec3}. */
    static void writeLpVec3(PacketBuffer packet, double x, double y, double z) {
        double sx = sanitizeLp(x);
        double sy = sanitizeLp(y);
        double sz = sanitizeLp(z);
        double max = Math.max(Math.abs(sx), Math.max(Math.abs(sy), Math.abs(sz)));
        if (max < 3.051944088384301E-5) {
            packet.writeByte(0);
            return;
        }
        long scale = (long) Math.ceil(max);
        boolean cont = (scale & 3L) != scale;
        long header = cont ? (scale & 3L) | 4L : scale;
        long packed = header | (packLp(sx / scale) << 3) | (packLp(sy / scale) << 18) | (packLp(sz / scale) << 33);
        packet.writeByte((byte) packed);
        packet.writeByte((byte) (packed >> 8));
        packet.writeInt((int) (packed >> 16));
        if (cont) {
            packet.writeVarInt((int) (scale >> 2));
        }
    }

    private static double sanitizeLp(double value) {
        return Double.isNaN(value) ? 0.0 : Math.clamp(value, -1.7179869183E10, 1.7179869183E10);
    }

    private static long packLp(double normalized) {
        return Math.round((normalized * 0.5 + 0.5) * 32766.0);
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
        emit(new WorldChange(() -> {
            world.reset(spawn.type.minSection(), spawn.type.sections());
            entities.clear();
        }));
        decoder = new ChunkDecoder(spawn.type.minSection(), spawn.type.sections(), version.blocks().stateCount(),
                registries.size("worldgen/biome"), version.protocol() >= 778);
        return new JoinGame(entityId, hardcore, spawn.dimension, spawn.type, spawn.gameMode, spawn.previousGameMode,
                viewDistance, simulationDistance, reducedDebugInfo, spawn.flat, spawn.seaLevel, enforcesSecureChat);
    }

    private Respawn readRespawn(PacketBuffer packet) throws IOException {
        SpawnInfo spawn = readSpawnInfo(packet);
        int keep = packet.readByte();
        emit(new WorldChange(() -> {
            world.reset(spawn.type.minSection(), spawn.type.sections());
            entities.clear();
        }));
        decoder = new ChunkDecoder(spawn.type.minSection(), spawn.type.sections(), version.blocks().stateCount(),
                registries.size("worldgen/biome"), version.protocol() >= 778);
        return new Respawn(spawn.dimension, spawn.type, spawn.gameMode, spawn.previousGameMode, spawn.flat, keep);
    }

    private record SpawnInfo(ServerRegistries.DimensionType type, String dimension, int gameMode,
                             int previousGameMode, boolean flat, int seaLevel) {
    }

    /** 26.3 / 26.4 {@code CommonPlayerSpawnInfo} (26.4 drops {@code seed} and {@code isDebug}). */
    private SpawnInfo readSpawnInfo(PacketBuffer packet) throws IOException {
        boolean v778 = version.protocol() >= 778;
        ServerRegistries.DimensionType type = registries.dimensionType(packet.readVarInt());
        String dimension = ServerRegistries.shorten(packet.readString());
        if (!v778) {
            packet.readLong();  // hashed seed (removed in 26.4)
        }
        int gameMode = packet.readVarInt();
        int previousGameMode = packet.readVarInt() - 1;  // optional var int: 0 none, else id + 1
        if (!v778) {
            packet.readBoolean();  // debug world (removed in 26.4)
        }
        boolean flat = packet.readBoolean();
        if (packet.readBoolean()) {  // last death location
            packet.readString();
            packet.readLong();
        }
        packet.readVarInt();  // portal cooldown
        int seaLevel = packet.readVarInt();
        return new SpawnInfo(type, dimension, gameMode, previousGameMode, flat, seaLevel);
    }

    /** ClientboundChunksBiomesPacket: list of (ChunkPos long, byte[] section biome containers). */
    private void readChunksBiomes(PacketBuffer packet) throws IOException {
        int count = ConfigurationPhase.count(packet);
        ChunkDecoder biomeDecoder = decoder;
        for (int i = 0; i < count; i++) {
            long packedPos = packet.readLong();
            int cx = (int) packedPos;
            int cz = (int) (packedPos >> 32);
            byte[] raw = packet.readByteArray(2 * 1024 * 1024);
            PacketBuffer data = PacketBuffer.wrap(raw);
            emit(new WorldChange(() -> world.updateColumnBiomes(cx, cz, data, biomeDecoder)));
        }
    }

    /** ClientboundMerchantOffersPacket: containerId, list of MerchantOffer, level, xp, showProgress, canRestock. */
    private void readMerchantOffers(PacketBuffer packet) {
        try {
            int containerId = packet.readVarInt();
            int count = ConfigurationPhase.count(packet);
            java.util.List<ModernInventory.MerchantOffer> offers = new java.util.ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                ModernItemStack costA = items.readItemCost(packet);
                ModernItemStack result = items.readStack(packet);
                ModernItemStack costB = packet.readBoolean() ? items.readItemCost(packet) : null;
                boolean outOfStock = packet.readBoolean();
                int uses = packet.readInt();
                int maxUses = packet.readInt();
                int xp = packet.readInt();
                int specialPriceDiff = packet.readInt();
                float priceMultiplier = packet.readFloat();
                int demand = packet.readInt();
                offers.add(new ModernInventory.MerchantOffer(costA, result, costB, outOfStock, uses, maxUses, xp,
                        specialPriceDiff, priceMultiplier, demand));
            }
            int level = packet.readVarInt();
            int xp = packet.readVarInt();
            boolean showProgress = packet.readBoolean();
            boolean canRestock = packet.readBoolean();
            emit(new WorldChange(() -> inventory.setMerchantOffers(containerId, offers, level, xp,
                    showProgress, canRestock)));
            emit(new MerchantOffers(containerId));
        } catch (IOException failure) {
            emit(new Unreadable("merchant_offers", failure.getMessage()));
        }
    }

    private void readLightUpdate(PacketBuffer packet) throws IOException {
        int x = packet.readVarInt();
        int z = packet.readVarInt();
        ChunkDecoder lightDecoder = decoder;
        PacketBuffer light = PacketBuffer.wrap(packet.copyRemaining());
        emit(new WorldChange(() -> world.updateColumnLight(x, z, light, lightDecoder)));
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
            emit(new WorldChange(() -> world.setState(x, y, z, state)));
            emit(new BlockChanged(x, y, z, state));
        }
    }

    private int state(int state) throws IOException {
        if (state < 0 || state >= version.blocks().stateCount()) {
            throw new IOException("Block state " + state + " out of range " + version.blocks().stateCount() + ".");
        }
        return state;
    }

    /** 26.x packs a block position as x (26 bits) << 38 | z (26) << 12 | y (12), signed (1.8 put y in the middle). */
    static long packBlockPos(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
    }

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
