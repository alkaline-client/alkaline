package alkaline.protocol.modern;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The player's inventory and the open container as a 26.3 server last described them. The server is
 * authoritative: Alkaline claims no predicted slots when it clicks, so every click is answered with the slots
 * it changed (one round trip, and no component hashes to match).
 *
 * <p>Container 0 is the player's own menu (26.3 {@code InventoryMenu}): 0 crafting result, 1–4 crafting grid,
 * 5–8 armour from head to feet, 9–35 main inventory, 36–44 hotbar, 45 offhand. Written on the reader thread,
 * read anywhere: synchronized.
 */
public final class ModernInventory {
    public static final int PLAYER_MENU = 0;
    public static final int PLAYER_SLOTS = 46;
    public static final int HOTBAR_START = 36;
    public static final int OFFHAND = 45;

    private final ModernItemStack[] player = new ModernItemStack[PLAYER_SLOTS];
    private int playerState;
    private int openId = -1;
    private int openMenuType = -1;
    private String openTitle = "";
    private ModernItemStack[] open = new ModernItemStack[0];
    private int openState;
    private final int[] openData = new int[16];
    private ModernItemStack carried;
    private int heldSlot;

    /** A slot of the player's menu, or null when empty. */
    public synchronized ModernItemStack playerSlot(int slot) {
        return player[slot];
    }

    /** The hotbar stack at 0..8, or null. */
    public synchronized ModernItemStack hotbar(int index) {
        return player[HOTBAR_START + index];
    }

    /** The selected hotbar slot, 0..8. */
    public synchronized int heldSlot() {
        return heldSlot;
    }

    public synchronized ModernItemStack heldItem() {
        return player[HOTBAR_START + heldSlot];
    }

    public synchronized ModernItemStack carried() {
        return carried;
    }

    /** The open container's id, or -1 when only the player's own menu is open. */
    public synchronized int openId() {
        return openId;
    }

    /** Menu type id (built-in {@code menu} registry) of the open container, or -1. */
    public synchronized int openMenuType() {
        return openMenuType;
    }

    public synchronized String openTitle() {
        return openTitle;
    }

    /** The open container's slots (its own followed by the player's main inventory and hotbar). */
    public synchronized List<ModernItemStack> openSlots() {
        return Collections.unmodifiableList(new ArrayList<>(Arrays.asList(open)));
    }

    /** A container property (furnace progress, enchantment costs...) by index, or 0. */
    public synchronized int openData(int index) {
        return index >= 0 && index < openData.length ? openData[index] : 0;
    }

    /** The state id the next click on {@code containerId} must carry. */
    synchronized int stateId(int containerId) {
        return containerId == PLAYER_MENU ? playerState : openState;
    }

    synchronized void setContent(int containerId, int state, List<ModernItemStack> items, ModernItemStack cursor) {
        if (containerId == PLAYER_MENU) {
            playerState = state;
            Arrays.fill(player, null);
            for (int slot = 0; slot < Math.min(items.size(), PLAYER_SLOTS); slot++) {
                player[slot] = items.get(slot);
            }
        } else if (containerId == openId) {
            openState = state;
            open = items.toArray(ModernItemStack[]::new);
        }
        carried = cursor;
    }

    /** Container Set Slot; returns whether the slot belonged to a known container. */
    synchronized boolean setSlot(int containerId, int state, int slot, ModernItemStack item) {
        if (containerId == PLAYER_MENU && slot >= 0 && slot < PLAYER_SLOTS) {
            playerState = state;
            player[slot] = item;
            return true;
        }
        if (containerId == openId && slot >= 0 && slot < open.length) {
            openState = state;
            open[slot] = item;
            return true;
        }
        return false;
    }

    /**
     * Set Player Inventory: a slot by the player's inventory index (26.3 {@code Inventory}): 0–8 hotbar, 9–35
     * main, 36–39 armour from feet to head, 40 offhand.
     */
    synchronized void setInventorySlot(int index, ModernItemStack item) {
        int slot;
        if (index >= 0 && index < 9) {
            slot = HOTBAR_START + index;
        } else if (index >= 9 && index < 36) {
            slot = index;
        } else if (index >= 36 && index < 40) {
            slot = 8 - (index - 36);
        } else if (index == 40) {
            slot = OFFHAND;
        } else {
            return;
        }
        player[slot] = item;
    }

    synchronized void setCarried(ModernItemStack item) {
        carried = item;
    }

    synchronized void setHeldSlot(int slot) {
        if (slot >= 0 && slot < 9) {
            heldSlot = slot;
        }
    }

    synchronized void open(int containerId, int menuType, String title) {
        openId = containerId;
        openMenuType = menuType;
        openTitle = title;
        open = new ModernItemStack[0];
        openState = 0;
        Arrays.fill(openData, 0);
    }

    synchronized void close(int containerId) {
        if (containerId == openId || containerId < 0) {
            openId = -1;
            openMenuType = -1;
            openTitle = "";
            open = new ModernItemStack[0];
        }
        carried = null;
    }

    synchronized void setData(int containerId, int index, int value) {
        if (containerId == openId && index >= 0 && index < openData.length) {
            openData[index] = value;
        }
    }
}
