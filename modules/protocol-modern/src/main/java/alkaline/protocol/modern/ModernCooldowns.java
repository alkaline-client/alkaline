package alkaline.protocol.modern;

import java.util.HashMap;
import java.util.Map;

/**
 * The local player's item cooldowns (26.3 {@code ItemCooldowns}): a group ({@code minecraft:ender_pearl}, or an
 * item's {@code use_cooldown} group) cools down for a number of client ticks. Game-thread state: apply the
 * {@link ModernSession.Cooldown} events and call {@link #tick} once per client tick.
 */
public final class ModernCooldowns {
    private record Window(int start, int end) {
    }

    private final Map<String, Window> cooldowns = new HashMap<>();
    private int tick;

    /** handleItemCooldown: a duration of 0 ends the group's cooldown. */
    public void apply(ModernSession.Cooldown event) {
        String group = ServerRegistries.shorten(event.group());
        if (event.ticks() == 0) {
            cooldowns.remove(group);
        } else {
            cooldowns.put(group, new Window(tick, tick + event.ticks()));
        }
    }

    /** ItemCooldowns.tick: ends the cooldowns whose time is up. */
    public void tick() {
        tick++;
        if (!cooldowns.isEmpty()) {
            cooldowns.values().removeIf(window -> window.end <= tick);
        }
    }

    /** ItemCooldowns.getCooldownPercent: the part still to wait, 1 just after it started, 0 when none. */
    public float remaining(String group, float partialTick) {
        Window window = cooldowns.get(ServerRegistries.shorten(group));
        if (window == null) {
            return 0.0F;
        }
        float duration = window.end - window.start;
        return Math.clamp((window.end - (tick + partialTick)) / duration, 0.0F, 1.0F);
    }

    public void clear() {
        cooldowns.clear();
    }
}
