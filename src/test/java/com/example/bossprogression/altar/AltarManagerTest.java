package com.example.bossprogression.altar;

import com.example.bossprogression.PluginTestBase;
import com.example.bossprogression.config.BossTier;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link AltarManager}.
 *
 * <p>Phase-1 regression tests: {@link AltarManager#handleGuiClick} must not
 * double-consume the revive item and must keep the victim dead when the actor
 * has no item (review finding #2).
 *
 * <p>Fix #5 (Top-10 #6): the two-player collision test proves that opening the
 * GUI of a second player no longer corrupts the slot -> dead player mapping of
 * the first player. Since the mapping now lives on the per-player
 * {@link AltarGuiHolder} attached to each GUI inventory, the test resolves the
 * holder the same way {@link AltarListener} does
 * ({@code event.getInventory().getHolder()}), using the player's open
 * inventory view as MockBukkit provides it
 * ({@code player.getOpenInventory().getTopInventory()}).
 */
class AltarManagerTest extends PluginTestBase {

    private PlayerMock addDeadPlayer(String name) {
        PlayerMock player = server.addPlayer(name);
        plugin.dataStore().markDead(player.getUniqueId());
        return player;
    }

    private void setupAltar() {
        plugin.progressionManager().setTier(1);
        plugin.dataStore().setAltarLocation(new Location(world, 0, 64, 0));
    }

    /**
     * R2-R3-4: the altar must run its revive flow through the central
     * {@link com.example.bossprogression.revive.ReviveManager} created in
     * onEnable — not through a second, separately constructed instance.
     */
    @Test
    void usesCentralReviveManagerInstance() {
        assertSame(plugin.reviveManager(), plugin.altarManager().reviveManager(),
                "AltarManager must reuse the central ReviveManager from onEnable");
    }

    @Test
    void altarGuiClickWithSingleItemConsumesExactlyOnce() {
        setupAltar();
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Healer");

        BossTier tier1 = plugin.configManager().getTier(1);
        assertNotNull(tier1);
        actor.getInventory().setItem(0, tier1.reviveItem().createItem(plugin, 1));

        assertTrue(plugin.altarManager().openGui(actor));
        AltarGuiHolder holder = (AltarGuiHolder) topInventory(actor).getHolder();
        plugin.altarManager().handleGuiClick(actor, holder, 0);

        // Revive succeeded — no NO_ITEM, victim is alive.
        assertFalse(plugin.dataStore().isDead(victim.getUniqueId()));
        // Exactly one item was consumed (the normal case is amount == 1,
        // so the slot must be empty and no second consumption is possible).
        assertNull(actor.getInventory().getItem(0));
        assertFalse(plugin.altarManager().openGui(actor)); // no more dead players
    }

    @Test
    void altarGuiClickWithoutItemDoesNotConsumeAndKeepsVictimDead() {
        setupAltar();
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Broke");

        assertTrue(plugin.altarManager().openGui(actor));
        AltarGuiHolder holder = (AltarGuiHolder) topInventory(actor).getHolder();
        plugin.altarManager().handleGuiClick(actor, holder, 0);

        assertTrue(plugin.dataStore().isDead(victim.getUniqueId()));
        assertNull(actor.getInventory().getItem(0));
    }

    /**
     * Fix #5 / Top-10 #6: two players open the altar GUI; the second player
     * must not corrupt the first player's slot mapping.
     *
     * <p>Scenario: dead player D belongs to player A's view. Player A opens
     * the GUI, then player B opens his own GUI. When A clicks the slot with D,
     * the revive must target D — and not be lost or redirected because B's GUI
     * open cleared a shared slot -> UUID map (old implementation).
     *
     * <p>Implementation note: MockBukkit 4.x tracks each player's open view in
     * {@code HumanEntityMock#inventoryView} ({@code openInventory(Inventory)}
     * sets it), so the test resolves the holder through the real Bukkit API
     * path — exactly what {@link AltarListener} does for
     * {@code InventoryClickEvent}.
     */
    @Test
    void secondPlayerOpeningGuiDoesNotCorruptFirstPlayersSlotMapping() {
        setupAltar();
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock playerA = server.addPlayer("PlayerA");
        PlayerMock playerB = server.addPlayer("PlayerB");

        BossTier tier1 = plugin.configManager().getTier(1);
        playerA.getInventory().setItem(0, tier1.reviveItem().createItem(plugin, 1));

        // A opens the GUI ...
        assertTrue(plugin.altarManager().openGui(playerA));
        AltarGuiHolder holderA = (AltarGuiHolder) topInventory(playerA).getHolder();
        assertEquals(playerA.getUniqueId(), holderA.getOwnerId());
        assertEquals(victim.getUniqueId(), holderA.getSlotOwner(0));

        // ... then B opens his own GUI. With the old shared slotOwners map
        // this step wiped A's mapping (slotOwners.clear()).
        assertTrue(plugin.altarManager().openGui(playerB));

        // A's mapping must survive and point at the correct dead player.
        assertEquals(playerA.getUniqueId(), holderA.getOwnerId(),
                "A's GUI must still belong to A");
        assertEquals(victim.getUniqueId(), holderA.getSlotOwner(0),
                "A's slot 0 must still map to the dead player A saw");
        assertEquals(holderA, topInventory(playerA).getHolder(),
                "A's open inventory must still carry A's holder");

        // Now A clicks: the revive must reach the correct (A's seen) target.
        plugin.altarManager().handleGuiClick(playerA, holderA, 0);

        assertFalse(plugin.dataStore().isDead(victim.getUniqueId()),
                "A's click must have revived A's target dead player");
        assertNull(playerA.getInventory().getItem(0),
                "revive item must be consumed exactly once");
        assertNull(playerB.getInventory().getItem(0),
                "B must not be affected by A's click");
    }

    /**
     * Unit test for {@link AltarGuiHolder}: the per-player slot mapping is
     * immutable and index-safe (out-of-range / negative slots resolve to null).
     */
    @Test
    void guiHolderResolvesSlotOwnersPerPlayer() {
        java.util.UUID ownerA = java.util.UUID.randomUUID();
        java.util.UUID ownerB = java.util.UUID.randomUUID();
        java.util.UUID dead1 = java.util.UUID.randomUUID();
        java.util.UUID dead2 = java.util.UUID.randomUUID();

        AltarGuiHolder holderA = new AltarGuiHolder(ownerA, java.util.List.of(dead1, dead2));
        AltarGuiHolder holderB = new AltarGuiHolder(ownerB, java.util.List.of(dead2));

        // Independent mappings: B's single slot never leaks into A's view.
        assertEquals(dead1, holderA.getSlotOwner(0));
        assertEquals(dead2, holderA.getSlotOwner(1));
        assertNull(holderA.getSlotOwner(2));
        assertNull(holderA.getSlotOwner(-1));

        assertEquals(dead2, holderB.getSlotOwner(0));
        assertNull(holderB.getSlotOwner(1));
        assertEquals(ownerA, holderA.getOwnerId());
        assertEquals(ownerB, holderB.getOwnerId());
    }

    /**
     * R2-R3-6 (Issue #25): with >27 dead players the 27 GUI slots must be
     * filled deterministically — the first 27 by UUID-string order — not in
     * the unsorted HashSet iteration order of the DataStore dead list.
     *
     * <p>msb 128 is marked first: {@code UUID.hashCode() = msb ^ lsb}, so it
     * sits in hash bucket 0 (iterated first pre-fix) while it is
     * lexicographically LAST in string order.
     */
    @Test
    void guiWithMoreThan27DeadPlayersFillsSlotsDeterministically() {
        setupAltar();

        plugin.dataStore().markDead(new java.util.UUID(128L, 0L));
        for (long msb = 65; msb <= 94; msb++) {
            plugin.dataStore().markDead(new java.util.UUID(msb, 0L));
        }
        // 30 UUIDs (msb 65..94) + msb 128 = 31 dead players (> 27 slots).
        assertEquals(31, plugin.dataStore().getDeadPlayers().size());

        PlayerMock actor = server.addPlayer("Actor");
        assertTrue(plugin.altarManager().openGui(actor));
        AltarGuiHolder holder = (AltarGuiHolder) topInventory(actor).getHolder();

        // First 27 in UUID-string order = msb 65..91 (msb 128 is hidden).
        for (int slot = 0; slot < 27; slot++) {
            assertEquals(new java.util.UUID(65L + slot, 0L), holder.getSlotOwner(slot),
                    "slot " + slot + " must hold the " + (slot + 1) + "-th UUID in string order");
        }
        assertNull(holder.getSlotOwner(27), "slots beyond 27 must be empty");

        // Reproducibility: re-opening yields the identical slot mapping.
        assertTrue(plugin.altarManager().openGui(actor));
        AltarGuiHolder reopened = (AltarGuiHolder) topInventory(actor).getHolder();
        for (int slot = 0; slot < 27; slot++) {
            assertEquals(holder.getSlotOwner(slot), reopened.getSlotOwner(slot),
                    "slot " + slot + " must be reproducible across GUI opens");
        }
    }

    /**
     * R2-R3-8 (Issue #27, point 8): with fewer dead players than GUI slots,
     * only the first N slots may be filled — the remaining slots must stay
     * empty (null) and carry no slot-owner mapping.
     */
    @Test
    void guiWithFewerDeadPlayersThanSlotsLeavesRemainingSlotsEmpty() {
        setupAltar();
        PlayerMock dead1 = addDeadPlayer("DeadOne");
        PlayerMock dead2 = addDeadPlayer("DeadTwo");
        PlayerMock dead3 = addDeadPlayer("DeadThree");

        PlayerMock actor = server.addPlayer("Priest");
        assertTrue(plugin.altarManager().openGui(actor));
        Inventory top = topInventory(actor);
        AltarGuiHolder holder = (AltarGuiHolder) top.getHolder();

        // The first N slots are filled with the dead players' heads ...
        for (int slot = 0; slot < 3; slot++) {
            assertNotNull(top.getItem(slot),
                    "slot " + slot + " must hold a dead-player entry");
            assertEquals(Material.PLAYER_HEAD, top.getItem(slot).getType());
        }
        // openGui fills the slots in UUID-string order (Fix caeb270), so
        // resolve the expected order the same way instead of assuming
        // creation order.
        java.util.List<java.util.UUID> sorted = java.util.List.of(dead1, dead2, dead3).stream()
                .map(PlayerMock::getUniqueId)
                .sorted(java.util.Comparator.comparing(java.util.UUID::toString))
                .toList();
        assertEquals(sorted.get(0), holder.getSlotOwner(0));
        assertEquals(sorted.get(1), holder.getSlotOwner(1));
        assertEquals(sorted.get(2), holder.getSlotOwner(2));

        // ... and every remaining slot stays empty (null item, no mapping).
        for (int slot = 3; slot < 27; slot++) {
            assertNull(top.getItem(slot), "slot " + slot + " must stay empty");
            assertNull(holder.getSlotOwner(slot),
                    "slot " + slot + " must not carry a slot-owner mapping");
        }
    }

    /**
     * R2-R3-8 (Issue #27, point 4): a dead player listed in the GUI that has
     * since gone offline must be silently skipped by {@code handleGuiClick}
     * — no revive is performed, the victim stays dead and the actor's item is
     * not consumed.
     */
    @Test
    void clickingSlotOfOfflineDeadPlayerIsSilentlyIgnored() {
        setupAltar();
        PlayerMock victim = addDeadPlayer("Ghost");
        PlayerMock actor = server.addPlayer("Healer");

        BossTier tier1 = plugin.configManager().getTier(1);
        assertNotNull(tier1);
        actor.getInventory().setItem(0, tier1.reviveItem().createItem(plugin, 1));

        assertTrue(plugin.altarManager().openGui(actor));
        AltarGuiHolder holder = (AltarGuiHolder) topInventory(actor).getHolder();
        assertEquals(victim.getUniqueId(), holder.getSlotOwner(0));

        // The listed victim logs out while the GUI is open.
        assertTrue(victim.disconnect(), "precondition: the dead player must disconnect");
        assertNull(org.bukkit.Bukkit.getPlayer(victim.getUniqueId()),
                "precondition: the dead player must be offline");

        plugin.altarManager().handleGuiClick(actor, holder, 0);

        assertTrue(plugin.dataStore().isDead(victim.getUniqueId()),
                "an offline dead player must not be revived");
        assertNotNull(actor.getInventory().getItem(0),
                "the actor's revive item must not be consumed for an offline target");
    }

    /** @return the top inventory of the player's currently open view (the altar GUI). */
    private Inventory topInventory(PlayerMock player) {
        Inventory top = player.getOpenInventory().getTopInventory();
        assertTrue(top != null && top.getHolder() instanceof AltarGuiHolder,
                "expected the player's open inventory to be an altar GUI");
        return top;
    }
}
