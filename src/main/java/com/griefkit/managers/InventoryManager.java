package com.griefkit.managers;

import java.util.function.Predicate;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/**
 * InventoryManager
 *
 * Purpose:
 * - Utility helpers for selecting hotbar slots + checking for required items.
 * - Maintains a simple "slot change packet resend throttler" so slot selection
 *   changes are reliably communicated even if packets are dropped / delayed.
 * - Provides a synchronized "offhand swap lock" that ensures only one routine
 *   does SWAP_ITEM_WITH_OFFHAND at a time, and automatically recovers from a
 *   stuck/forgotten swap after OFFHAND_SWAP_STALE_MS.
 * - Provides a basic "hotbar swap session" so modules like PlacementManager
 *   can temporarily take over the selected hotbar slot and restore it later.
 * - Provides a TPS-synced "silent swap" helper that:
 *      1) switches to a target hotbar slot
 *      2) performs a supplied use-action
 *      3) switches back to the original slot
 *   all in a single tick so the user never sees the intermediate selection.
 *
 * Important behavior notes:
 * - beginOffhandSwap() sends SWAP_ITEM_WITH_OFFHAND and sets offhandSwapped=true
 * - endOffhandSwap() sends SWAP_ITEM_WITH_OFFHAND again to revert and clears the flag
 * - beginHotbarSwapSession() remembers the original selectedSlot for this player
 * - endHotbarSwapSession() restores that slot
 *
 * Mapped for Minecraft 1.21.8 (Yarn):
 * - Uses PlayerInventory.getSelectedSlot()/setSelectedSlot(int).
 */
public class InventoryManager {
    /**
     * Mutex protecting offhandSwapped/offhandSwapStartedMs so that concurrent code
     * doesn't interleave swaps (which would desync your assumptions about what's in hand).
     */
    private final Object offhandLock = new Object();

    /** Whether we believe we've swapped items between mainhand and offhand. */
    private boolean offhandSwapped = false;

    /** When we started the current swap session (for stale recovery). */
    private long offhandSwapStartedMs = 0L;

    /**
     * If a swap stays "active" longer than this, we assume something went wrong
     * (e.g., code forgot to call endOffhandSwap) and allow a new swap session.
     */
    private static final long OFFHAND_SWAP_STALE_MS = 1500L;

    /**
     * Slot resend tracking:
     * Some servers/clients can be finicky about slot packets, so this lets you resend
     * if:
     * - we changed the slot locally, OR
     * - we haven't sent this slot recently, OR
     * - enough time has passed that a resend is useful.
     */
    private int lastSentSlot = -1;
    private long lastSentSlotMs = 0L;

    /** Cooldown before we consider resending the selected slot packet. */
    private static final long RESEND_SLOT_AFTER_MS = 400L;

    /**
     * Simple hotbar swap session:
     * - hotbarSwapActive: true while a module "owns" the selected slot and expects it restored later
     * - hotbarOriginalSlot: the selected slot when the session began
     *
     * This is inspired by the SwapManager pattern: one module can temporarily change
     * selectedSlot many times, then restore it when done.
     */
    private final Object hotbarSwapLock = new Object();
    private boolean hotbarSwapActive = false;
    private int hotbarOriginalSlot = -1;

    /**
     * TPS-synced "silent swap" tracking:
     * Used to avoid spamming silent swaps faster than the server's effective tick rate.
     */
    private long lastSilentSwapMs = 0L;

    // -------------------------------------------------------------------------
    // Hotbar search helpers
    // -------------------------------------------------------------------------

    /**
     * Finds the first hotbar slot [0..8] whose Item matches the predicate.
     * Returns -1 if not found.
     */
    public int findHotbarSlot(PlayerInventory inv, Predicate<Item> match) {
        for (int i = 0; i < 9; ++i) {
            Item item = inv.getStack(i).getItem();
            if (!match.test(item)) continue;
            return i;
        }
        return -1;
    }

    /**
     * Finds the first hotbar slot [0..8] whose stack:
     * - is not empty
     * - has at least minCount
     * - and whose Item matches the predicate
     *
     * Returns -1 if no slot qualifies.
     */
    public int findHotbarSlotWithCountAtLeast(PlayerInventory inv, Predicate<Item> match, int minCount) {
        for (int i = 0; i < 9; ++i) {
            ItemStack stack = inv.getStack(i);

            // Skip empty or insufficient stacks early.
            if (stack.isEmpty() || stack.getCount() < minCount) continue;

            Item item = stack.getItem();
            if (!match.test(item)) continue;

            return i;
        }
        return -1;
    }

    /**
     * Convenience: does the hotbar contain at least minCount of an item matching match?
     */
    public boolean hasHotbarStackAtLeast(PlayerInventory inv, Predicate<Item> match, int minCount) {
        return this.findHotbarSlotWithCountAtLeast(inv, match, minCount) != -1;
    }

    // -------------------------------------------------------------------------
    // Selected slot handling
    // -------------------------------------------------------------------------

    /**
     * Ensures the client's selected hotbar slot is set to 'slot' and (if needed)
     * sends UpdateSelectedSlotC2SPacket to notify the server.
     *
     * Returns true if inputs are valid and we performed the action; false if player null
     * or slot outside 0..8.
     */
    public boolean ensureSelectedSlot(ClientPlayerEntity player, int slot) {
        if (player == null) return false;
        if (slot < 0 || slot > 8) return false;

        PlayerInventory inv = player.getInventory();

        // 1.21.8: use accessor methods
        int selected = inv.getSelectedSlot();
        if (selected != slot) {
            // Update local selection immediately.
            inv.setSelectedSlot(slot);
        }

        long now = System.currentTimeMillis();

        boolean shouldSend =
            selected != slot ||
                this.lastSentSlot != slot ||
                now - this.lastSentSlotMs > RESEND_SLOT_AFTER_MS;

        if (shouldSend) {
            player.networkHandler.sendPacket(new UpdateSelectedSlotC2SPacket(slot));
            this.lastSentSlot = slot;
            this.lastSentSlotMs = now;
        }

        return true;
    }

    // -------------------------------------------------------------------------
    // Hotbar swap session (inspired by SwapManager, but simplified)
    // -------------------------------------------------------------------------

    /**
     * Begins a "hotbar swap session":
     *
     * - Remembers the player's current selectedSlot as the original.
     * - Does NOT itself change the selectedSlot; callers still use ensureSelectedSlot
     *   for each target. This just centralizes the "remember & restore" behavior.
     *
     * Returns:
     * - true if we successfully began a session (or one is already active).
     * - false only if player is null.
     *
     * You can safely call this multiple times; only the first call actually
     * snapshots the original slot.
     */
    public boolean beginHotbarSwapSession(ClientPlayerEntity player) {
        if (player == null) return false;

        synchronized (this.hotbarSwapLock) {
            if (!this.hotbarSwapActive) {
                this.hotbarSwapActive = true;
                // 1.21.8: accessor
                this.hotbarOriginalSlot = player.getInventory().getSelectedSlot();
            }
        }

        return true;
    }

    /**
     * Ends a hotbar swap session:
     * - Restores the original selectedSlot captured at beginHotbarSwapSession.
     * - Sends an UpdateSelectedSlotC2SPacket via ensureSelectedSlot.
     */
    public void endHotbarSwapSession(ClientPlayerEntity player) {
        if (player == null) return;

        int original;
        synchronized (this.hotbarSwapLock) {
            if (!this.hotbarSwapActive) return;

            original = this.hotbarOriginalSlot;
            this.hotbarSwapActive = false;
            this.hotbarOriginalSlot = -1;
        }

        // Restore original slot and notify server.
        this.ensureSelectedSlot(player, original);
    }

    public boolean isHotbarSwapActive() {
        synchronized (this.hotbarSwapLock) {
            return this.hotbarSwapActive;
        }
    }

    // -------------------------------------------------------------------------
    // Offhand swap logic
    // -------------------------------------------------------------------------

    /**
     * Attempts to begin an "offhand swap session".
     */
    public boolean beginOffhandSwap(ClientPlayerEntity player) {
        if (player == null) return false;

        synchronized (this.offhandLock) {
            if (this.offhandSwapped) {
                long now = System.currentTimeMillis();

                // If this swap session has been active too long, treat it as stuck and reset.
                if (this.offhandSwapStartedMs != 0L && now - this.offhandSwapStartedMs > OFFHAND_SWAP_STALE_MS) {
                    this.offhandSwapped = false;
                    this.offhandSwapStartedMs = 0L;
                } else {
                    // Another routine is currently in a swap session (or we believe it is).
                    return false;
                }
            }

            // Swap mainhand <-> offhand on the server.
            player.networkHandler.sendPacket(
                new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                    BlockPos.ORIGIN,
                    Direction.DOWN
                )
            );

            this.offhandSwapped = true;
            this.offhandSwapStartedMs = System.currentTimeMillis();
            return true;
        }
    }

    /**
     * Ends an active offhand swap session by sending SWAP_ITEM_WITH_OFFHAND again,
     * returning hands to the original state, and clearing the local flag.
     */
    public void endOffhandSwap(ClientPlayerEntity player) {
        if (player == null) return;

        synchronized (this.offhandLock) {
            if (!this.offhandSwapped) return;

            player.networkHandler.sendPacket(
                new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND,
                    BlockPos.ORIGIN,
                    Direction.DOWN
                )
            );

            this.offhandSwapped = false;
            this.offhandSwapStartedMs = 0L;
        }
    }

    public boolean isOffhandSwapped() {
        synchronized (this.offhandLock) {
            return this.offhandSwapped;
        }
    }

    public void forceEndOffhandSwap(ClientPlayerEntity player) {
        synchronized (this.offhandLock) {
            if (!this.offhandSwapped) return;
        }
        this.endOffhandSwap(player);
    }

    // -------------------------------------------------------------------------
    // TPS-synced "silent swap" helpers
    // -------------------------------------------------------------------------

    /**
     * Converts a number of server ticks at a given TPS into milliseconds.
     *
     * If tps <= 0, falls back to 20.0 TPS.
     */
    private static long ticksToMs(double tps, int ticks) {
        if (ticks <= 0) return 0L;
        if (tps <= 0.0) tps = 20.0;
        double tickMs = 1000.0 / tps;
        return (long) (tickMs * ticks);
    }

    /**
     * Returns true if a TPS-synced silent swap is allowed right now, based on:
     * - the last time we performed a silent swap, and
     * - the desired minimum number of server ticks between swaps.
     *
     * This is intentionally generic: you pass in your current TPS estimate
     * (e.g. from your TickRate/TPS manager) and the "cooldown" in ticks.
     */
    public boolean canDoSilentSwap(double serverTps, int minTicksBetweenSwaps) {
        long now = System.currentTimeMillis();
        long minDelta = ticksToMs(serverTps, minTicksBetweenSwaps);
        return now - this.lastSilentSwapMs >= minDelta;
    }

    /**
     * Performs a one-tick "silent swap" to a target hotbar slot:
     *
     *  1) Remember the current selectedSlot.
     *  2) ensureSelectedSlot(player, targetHotbarSlot)
     *  3) run useAction (send your use/place/interact packets here)
     *  4) ensureSelectedSlot(player, originalSlot)
     *
     * If called from code that only runs once per client tick, the player will
     * never visually see the hotbar selection change – the swap happens entirely
     * within the same tick.
     *
     * The TPS sync here is used only as a cooldown to avoid performing silent
     * swaps more often than minTicksBetweenSwaps server ticks.
     *
     * @param player                 Client player.
     * @param targetHotbarSlot       Hotbar slot [0..8] to temporarily select.
     * @param useAction              Runnable that performs the actual use logic.
     *                                (e.g., sending a PlayerInteractBlockC2SPacket)
     * @param serverTps              Current server TPS estimate.
     * @param minTicksBetweenSwaps   Required ticks between swaps (cooldown).
     * @return true if the silent swap was performed, false otherwise.
     */
    public boolean doSilentSwapUse(
        ClientPlayerEntity player,
        int targetHotbarSlot,
        Runnable useAction,
        double serverTps,
        int minTicksBetweenSwaps
    ) {
        if (player == null) return false;
        if (targetHotbarSlot < 0 || targetHotbarSlot > 8) return false;
        if (!canDoSilentSwap(serverTps, minTicksBetweenSwaps)) return false;

        PlayerInventory inv = player.getInventory();
        int original = inv.getSelectedSlot();

        // 1. switch to target slot
        this.ensureSelectedSlot(player, targetHotbarSlot);

        // 2. perform the use action while this slot is selected
        if (useAction != null) {
            useAction.run();
        }

        // 3. immediately switch back to original slot
        this.ensureSelectedSlot(player, original);

        this.lastSilentSwapMs = System.currentTimeMillis();
        return true;
    }

    /**
     * Convenience overload that assumes 20 TPS (vanilla) and only takes a
     * tick-based cooldown.
     */
    public boolean doSilentSwapUse(
        ClientPlayerEntity player,
        int targetHotbarSlot,
        Runnable useAction,
        int minTicksBetweenSwaps
    ) {
        return doSilentSwapUse(player, targetHotbarSlot, useAction, 20.0, minTicksBetweenSwaps);
    }

    // -------------------------------------------------------------------------
    // Reset
    // -------------------------------------------------------------------------

    /**
     * Clears transient tracking:
     * - slot resend tracking
     * - offhand swap session state
     * - hotbar swap session state
     * - silent swap cooldown state
     *
     * Useful when resetting modules or on world change, etc.
     */
    public void resetTransientState() {
        this.lastSentSlot = -1;
        this.lastSentSlotMs = 0L;

        synchronized (this.offhandLock) {
            this.offhandSwapped = false;
            this.offhandSwapStartedMs = 0L;
        }

        synchronized (this.hotbarSwapLock) {
            this.hotbarSwapActive = false;
            this.hotbarOriginalSlot = -1;
        }

        this.lastSilentSwapMs = 0L;
    }
}
