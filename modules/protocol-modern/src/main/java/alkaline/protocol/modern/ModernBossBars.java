package alkaline.protocol.modern;

import alkaline.game.data.nbt.Nbt;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The boss bars a 26.3 server shows, in the order they were added (26.3 {@code BossHealthOverlay.update} with
 * {@code LerpingBossEvent}): a progress change eases to its target over 100 ms. Game-thread state; pass the
 * clock in milliseconds so the overlay and tests share one time source.
 */
public final class ModernBossBars {
    // ClientboundBossEventPacket.OperationType ordinals
    static final int ADD = 0;
    static final int REMOVE = 1;
    static final int UPDATE_PROGRESS = 2;
    static final int UPDATE_NAME = 3;
    static final int UPDATE_STYLE = 4;
    static final int UPDATE_PROPERTIES = 5;
    // BossEvent.BossBarColor and BossBarOverlay value counts
    static final int COLORS = 7;
    static final int OVERLAYS = 5;
    private static final float LERP_MILLISECONDS = 100.0F;

    /** One bar. Colour 0 pink, 1 blue, 2 red, 3 green, 4 yellow, 5 purple, 6 white; overlay 0 solid, 1..4 notched. */
    public static final class Bar {
        private final UUID id;
        private Nbt name;
        private float from;
        private float target;
        private long setMillis;
        private int color;
        private int overlay;
        private int flags;

        Bar(UUID id) {
            this.id = id;
        }

        public UUID id() {
            return id;
        }

        public Nbt name() {
            return name;
        }

        /** LerpingBossEvent.getProgress: 0..1, easing linearly to the latest value over 100 ms. */
        public float progress(long nowMillis) {
            float alpha = Math.clamp((nowMillis - setMillis) / LERP_MILLISECONDS, 0.0F, 1.0F);
            return from + alpha * (target - from);
        }

        public int color() {
            return color;
        }

        /** 0 progress (one bar), 1..4 notched into 6, 10, 12 or 20 segments. */
        public int overlay() {
            return overlay;
        }

        public boolean darkenScreen() {
            return (flags & 1) != 0;
        }

        public boolean bossMusic() {
            return (flags & 2) != 0;
        }

        public boolean worldFog() {
            return (flags & 4) != 0;
        }
    }

    private final Map<UUID, Bar> bars = new LinkedHashMap<>();
    private int version;

    public int version() {
        return version;
    }

    /** The bars, top to bottom. */
    public Collection<Bar> all() {
        return Collections.unmodifiableCollection(bars.values());
    }

    public void clear() {
        bars.clear();
        version++;
    }

    /** Applies a boss event at {@code nowMillis}; an update for an unknown bar is ignored. */
    public void apply(ModernSession.BossBar event, long nowMillis) {
        if (event.operation() == ADD) {
            Bar bar = new Bar(event.id());
            bar.name = event.name();
            bar.from = event.progress();
            bar.target = event.progress();
            bar.setMillis = nowMillis;
            bar.color = event.color();
            bar.overlay = event.overlay();
            bar.flags = event.flags();
            bars.put(event.id(), bar);
        } else if (event.operation() == REMOVE) {
            bars.remove(event.id());
        } else {
            Bar bar = bars.get(event.id());
            if (bar == null) {
                return;
            }
            switch (event.operation()) {
                case UPDATE_PROGRESS -> {
                    bar.from = bar.progress(nowMillis);
                    bar.target = event.progress();
                    bar.setMillis = nowMillis;
                }
                case UPDATE_NAME -> bar.name = event.name();
                case UPDATE_STYLE -> {
                    bar.color = event.color();
                    bar.overlay = event.overlay();
                }
                case UPDATE_PROPERTIES -> bar.flags = event.flags();
                default -> {
                    return;
                }
            }
        }
        version++;
    }
}
