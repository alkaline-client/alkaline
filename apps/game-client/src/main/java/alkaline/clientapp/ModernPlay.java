package alkaline.clientapp;

import alkaline.client.settings.ClientSettings;
import alkaline.config.ConfigSnapshot;
import alkaline.game.data.nbt.Nbt;
import alkaline.protocol.modern.ModernBossBars;
import alkaline.protocol.modern.ModernMovement;
import alkaline.protocol.modern.ModernPlayerList;
import alkaline.protocol.modern.ModernScoreboard;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.Text;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.function.Consumer;

/**
 * A 26.3+ server joined as a preview (decision 0029): the session, the player's ported 26.3 movement on the 20 Hz
 * tick, chat, and the HUD state 26.3's {@code Hud} keeps (titles, the action bar, the tab list, the scoreboard,
 * boss bars, health and experience). No world, entity or item is drawn yet; the menu background stays behind the
 * HUD. Render thread only.
 */
public final class ModernPlay implements AutoCloseable {
    /** A chat line (§ formatted), the tick it arrived, and its arrival order. */
    record ChatLine(String text, long tick, long serial) {
    }

    /** What the death screen needs: called when the player dies, and when they are alive again. */
    interface Life {
        void died(boolean hardcore);

        void alive();
    }

    private static final int MAX_CHAT = 100;
    // Hud.setOverlayMessage and Hud.resetTitleTimes
    private static final int ACTION_BAR_TICKS = 60;
    private static final int TITLE_FADE_IN = 10;
    private static final int TITLE_STAY = 70;
    private static final int TITLE_FADE_OUT = 20;
    /** BossHealthOverlay's segment counts by overlay (progress, notched 6, 10, 12 and 20). */
    private static final int[] NOTCHES = {0, 6, 10, 12, 20};

    private final ModernSession session;
    private final ModernMovement movement;
    private final ModernPlayerList players = new ModernPlayerList();
    private final ModernScoreboard scoreboard = new ModernScoreboard();
    private final ModernBossBars bossBars = new ModernBossBars();
    private final Consumer<String> ended;
    private final Life life;
    private final ArrayDeque<ChatLine> chat = new ArrayDeque<>();
    private int chatVersion;
    private long chatSerial;
    private boolean gone;

    private long ticks;
    private float yaw;
    private float pitch;
    private double previousX;
    private double previousZ;
    private boolean placed;
    private boolean loaded;
    private boolean dead;
    private boolean hardcore;
    private float health = 20f;
    private int food = 20;
    private float saturation = 5f;
    private float experience;
    private int level;
    private int gameMode;
    private int selected;

    private String title = "";
    private String subtitle = "";
    private int titleTicks;
    private int fadeIn = TITLE_FADE_IN;
    private int stay = TITLE_STAY;
    private int fadeOut = TITLE_FADE_OUT;
    private String actionBar = "";
    private int actionBarTicks;

    ModernPlay(ModernSession session, Consumer<String> ended, Life life) {
        this.session = session;
        this.ended = ended;
        this.life = life;
        this.movement = new ModernMovement(session.version(), session.registries(), session.world());
    }

    // ---- the tick -------------------------------------------------------------------------------------------

    /**
     * One client tick: the server's events in order, then the HUD timers, then (once the server has placed the
     * player) one tick of movement from the held keys, its packets and Client Tick End, as 26.3's client tick.
     */
    void tick(boolean controls, ConfigSnapshot settings, boolean[] keys, boolean[] buttons) {
        session.drainEvents(this::apply);
        if (gone) {
            return;
        }
        ticks++;
        if (actionBarTicks > 0) {
            actionBarTicks--;
        }
        if (titleTicks > 0 && --titleTicks <= 0) {
            title = "";
            subtitle = "";
        }
        if (!placed) {
            return;
        }
        try {
            if (!loaded && session.world().isLoaded(Math.floorDiv((int) Math.floor(movement.x()), 16),
                    Math.floorDiv((int) Math.floor(movement.z()), 16))) {
                loaded = true;
                session.sendPlayerLoaded();
            }
            previousX = movement.x();
            previousZ = movement.z();
            movement.tick(controls && !dead ? input(settings, keys, buttons) : ModernMovement.Input.NONE, yaw, pitch);
            session.sendMovement(movement);
            session.sendTickEnd();
            session.entities().tick();
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    /** The Controls bindings as 26.3 movement keys; Auto sprint sprints walking forward. */
    private static ModernMovement.Input input(ConfigSnapshot settings, boolean[] keys, boolean[] buttons) {
        boolean forward = PlaySession.held(settings.get(ClientSettings.KEY_FORWARD), keys, buttons);
        boolean sprint = PlaySession.held(settings.get(ClientSettings.KEY_SPRINT), keys, buttons)
                || settings.get(ClientSettings.AUTO_SPRINT) && forward;
        return new ModernMovement.Input(forward, PlaySession.held(settings.get(ClientSettings.KEY_BACK), keys, buttons),
                PlaySession.held(settings.get(ClientSettings.KEY_LEFT), keys, buttons),
                PlaySession.held(settings.get(ClientSettings.KEY_RIGHT), keys, buttons),
                PlaySession.held(settings.get(ClientSettings.KEY_JUMP), keys, buttons),
                PlaySession.held(settings.get(ClientSettings.KEY_SNEAK), keys, buttons), sprint);
    }

    /** Relative mouse motion turns the player, as {@link PlaySession#look} does. */
    void look(float dx, float dy, ConfigSnapshot settings) {
        float degrees = PlaySession.degreesPerCount(settings, 1f);
        int invert = settings.get(ClientSettings.INVERT_MOUSE) ? -1 : 1;
        yaw += dx * degrees;
        pitch = Math.clamp(pitch + dy * degrees * invert, -90f, 90f);
    }

    private void apply(ModernSession.Event event) {
        if (players.apply(event) || scoreboard.apply(event)) {
            return;
        }
        try {
            switch (event) {
                case ModernSession.Teleport teleport -> {
                    movement.teleport(teleport);
                    yaw = movement.yaw();
                    pitch = movement.pitch();
                    placed = true;
                    session.acceptTeleport(teleport.id(), movement.x(), movement.y(), movement.z(), yaw, pitch);
                }
                case ModernSession.Rotate rotate -> {
                    yaw = (rotate.relativeYaw() ? yaw : 0f) + rotate.yaw();
                    pitch = Math.clamp((rotate.relativePitch() ? pitch : 0f) + rotate.pitch(), -90f, 90f);
                }
                case ModernSession.JoinGame join -> {
                    hardcore = join.hardcore();
                    gameMode(join.gameMode());
                    movement.fastLava(join.type().fastLava());
                }
                case ModernSession.Respawn respawn -> {
                    gameMode(respawn.gameMode());
                    movement.fastLava(respawn.type().fastLava());
                    placed = false;
                    loaded = false;
                }
                case ModernSession.GameEvent game when game.type() == 3 -> gameMode((int) game.value());
                case ModernSession.Health vitals -> health(vitals);
                case ModernSession.Experience points -> {
                    experience = points.progress();
                    level = points.level();
                }
                case ModernSession.HeldSlot slot -> selected = slot.slot();
                case ModernSession.Attributes attributes -> movement.attributes().apply(attributes.snapshots());
                case ModernSession.Motion motion -> movement.setMotion(motion.x(), motion.y(), motion.z());
                case ModernSession.Knockback push -> movement.addMotion(push.x(), push.y(), push.z());
                case ModernSession.Abilities abilities ->
                        movement.abilities(abilities.flying(), abilities.mayFly(), abilities.flyingSpeed());
                case ModernSession.Effect effect -> movement.effect(effect.effect(), effect.amplifier());
                case ModernSession.SharedFlags flags -> movement.sharedFlags(flags.flags());
                case ModernSession.Border border -> border.applyTo(movement.border());
                case ModernSession.SystemChat line -> {
                    String text = line.component() != null ? Text.legacy(line.component()) : line.text();
                    if (line.overlay()) {
                        actionBar(text);
                    } else {
                        addChat(text);
                    }
                }
                case ModernSession.PlayerChat line ->
                        addChat(line.senderName() == null ? line.text() : "<" + line.senderName() + "> " + line.text());
                case ModernSession.ActionBar bar -> actionBar(Text.legacy(bar.text()));
                case ModernSession.Title shown -> {
                    title = Text.legacy(shown.text());
                    titleTicks = fadeIn + stay + fadeOut;
                }
                case ModernSession.Subtitle shown -> subtitle = Text.legacy(shown.text());
                case ModernSession.TitleTimes times -> {
                    fadeIn = times.fadeIn() >= 0 ? times.fadeIn() : fadeIn;
                    stay = times.stay() >= 0 ? times.stay() : stay;
                    fadeOut = times.fadeOut() >= 0 ? times.fadeOut() : fadeOut;
                    if (titleTicks > 0) {
                        titleTicks = fadeIn + stay + fadeOut;
                    }
                }
                case ModernSession.ClearTitles clear -> {
                    title = "";
                    subtitle = "";
                    titleTicks = 0;
                    if (clear.resetTimes()) {
                        fadeIn = TITLE_FADE_IN;
                        stay = TITLE_STAY;
                        fadeOut = TITLE_FADE_OUT;
                    }
                }
                case ModernSession.BossBar bar -> bossBars.apply(bar, System.currentTimeMillis());
                case ModernSession.Reconfigured ignored -> {
                    // a proxy moved the player to another server: 26.3 starts a new level and HUD state
                    players.clear();
                    scoreboard.clear();
                    bossBars.clear();
                    placed = false;
                    loaded = false;
                }
                case ModernSession.Disconnected disconnected -> end(disconnected.reason());
                case ModernSession.Unreadable unreadable ->
                        System.err.println("Alkaline: unreadable 26.3 packet " + unreadable.packet() + ": "
                                + unreadable.reason());
                default -> {
                }
            }
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    private void gameMode(int mode) {
        gameMode = mode;
        movement.gameMode(mode);
    }

    /** Set Health: the death screen opens at zero, and closes when the respawned player has health again. */
    private void health(ModernSession.Health vitals) {
        health = vitals.health();
        food = vitals.food();
        saturation = vitals.saturation();
        movement.food(food);
        if (health <= 0f && !dead) {
            dead = true;
            life.died(hardcore);
        } else if (health > 0f && dead) {
            dead = false;
            life.alive();
        }
    }

    private void actionBar(String text) {
        actionBar = text;
        actionBarTicks = ACTION_BAR_TICKS;
    }

    private void addChat(String text) {
        chat.addFirst(new ChatLine(text, ticks, chatSerial++));
        while (chat.size() > MAX_CHAT) {
            chat.removeLast();
        }
        chatVersion++;
    }

    private void end(String reason) {
        if (!gone) {
            gone = true;
            ended.accept(reason);
        }
    }

    // ---- what the player does -------------------------------------------------------------------------------

    /** A line typed in chat; a leading slash runs a command. A refused line shows why, in red. */
    void sendChat(String line) {
        try {
            String refused = session.sendChat(line);
            if (refused != null) {
                addChat("§c" + refused);
            }
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    void select(int slot) {
        int wrapped = Math.floorMod(slot, 9);
        if (wrapped != selected) {
            selected = wrapped;
            try {
                session.selectHotbar(wrapped);
            } catch (IOException failure) {
                end(failure.getMessage());
            }
        }
    }

    void respawn() {
        try {
            session.sendRespawn();
        } catch (IOException failure) {
            end(failure.getMessage());
        }
    }

    @Override
    public void close() {
        session.close();
    }

    // ---- what the HUD reads ---------------------------------------------------------------------------------

    ModernPlayerList players() {
        return players;
    }

    ModernScoreboard scoreboard() {
        return scoreboard;
    }

    ModernBossBars bossBars() {
        return bossBars;
    }

    /** Kept chat lines, newest first. */
    java.util.Collection<ChatLine> chat() {
        return chat;
    }

    int chatVersion() {
        return chatVersion;
    }

    String selfName() {
        return session.profile().name();
    }

    java.util.UUID self() {
        return session.profile().uuid();
    }

    ModernMovement movement() {
        return movement;
    }

    float yaw() {
        return yaw;
    }

    /** Horizontal speed over the last tick, in blocks per second. */
    float speed() {
        double dx = movement.x() - previousX;
        double dz = movement.z() - previousZ;
        return placed ? (float) (Math.sqrt(dx * dx + dz * dz) * 20.0) : 0f;
    }

    long ticks() {
        return ticks;
    }

    float health() {
        return health;
    }

    int food() {
        return food;
    }

    float saturation() {
        return saturation;
    }

    float experience() {
        return experience;
    }

    int level() {
        return level;
    }

    int gameMode() {
        return gameMode;
    }

    int selected() {
        return selected;
    }

    String title() {
        return titleTicks > 0 ? title : "";
    }

    String subtitle() {
        return titleTicks > 0 ? subtitle : "";
    }

    /** Hud.extractTitle's alpha: fading in, holding, fading out. */
    float titleAlpha(float partialTick) {
        if (titleTicks <= 0 || title.isEmpty()) {
            return 0f;
        }
        float t = titleTicks - partialTick;
        int alpha = 255;
        if (titleTicks > fadeOut + stay) {
            alpha = (int) ((fadeIn + stay + fadeOut - t) * 255f / fadeIn);
        }
        if (titleTicks <= fadeOut) {
            alpha = (int) (t * 255f / fadeOut);
        }
        return Math.clamp(alpha, 0, 255) / 255f;
    }

    String actionBar() {
        return actionBarTicks > 0 ? actionBar : "";
    }

    /** Hud.extractOverlayMessage's alpha: full, then fading over the last 20 ticks. */
    float actionBarAlpha(float partialTick) {
        if (actionBarTicks <= 0) {
            return 0f;
        }
        return Math.clamp((int) ((actionBarTicks - partialTick) * 255f / 20f), 0, 255) / 255f;
    }

    /** The tab list's header and footer as § text, "" for none. */
    String header() {
        return legacy(players.header());
    }

    String footer() {
        return legacy(players.footer());
    }

    static String legacy(Nbt component) {
        return component == null ? "" : Text.legacy(component);
    }

    /** Segments a boss bar overlay draws. */
    static int notches(int overlay) {
        return overlay >= 0 && overlay < NOTCHES.length ? NOTCHES[overlay] : 0;
    }

    /** Boss bars in the order the server added them. */
    List<ModernBossBars.Bar> bars() {
        return List.copyOf(bossBars.all());
    }
}
