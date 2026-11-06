package com.example.bossprogression.altar;

import com.example.bossprogression.PluginTestBase;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link AltarListener} (Fix-12a test backlog): the block
 * right-click trigger for the altar GUI and the auto-close task lifecycle
 * (cancelled on {@code InventoryCloseEvent} and {@code PlayerQuitEvent},
 * never stacked on re-open).
 *
 * <p>Setup mirrors {@link AltarManagerTest}: the altar is registered via
 * {@code DataStore#setAltarLocation} + {@code ProgressionManager#setTier},
 * dead players via {@code DataStore#markDead}. Events are dispatched through
 * {@code server.getPluginManager().callEvent(...)} — the listener is
 * auto-registered by the plugin load in {@link PluginTestBase}.
 *
 * <p>Auto-close task state is observed through the scheduler's pending
 * plugin tasks (same technique as {@link PluginLifecycleTest}), using
 * deltas against a pre-open baseline so the assertions stay independent
 * of other plugin-owned tasks (e.g. the structure poll timer).
 */
class AltarListenerTest extends PluginTestBase {

    private void setupAltar() {
        plugin.progressionManager().setTier(1);
        plugin.dataStore().setAltarLocation(new Location(world, 0, 64, 0));
    }

    private PlayerMock addDeadPlayer(String name) {
        PlayerMock player = server.addPlayer(name);
        plugin.dataStore().markDead(player.getUniqueId());
        return player;
    }

    /** @return the configured altar block (material from config.yml, not hardcoded here). */
    private Block altarBlock() {
        Block block = world.getBlockAt(0, 64, 0);
        block.setType(plugin.altarManager().getAltarBlock());
        return block;
    }

    private PlayerInteractEvent rightClick(PlayerMock player, Block block) {
        PlayerInteractEvent event = new PlayerInteractEvent(
                player, org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK,
                new ItemStack(Material.STICK), block, BlockFace.UP);
        server.getPluginManager().callEvent(event);
        return event;
    }

    private boolean hasAltarGui(PlayerMock player) {
        Inventory top = player.getOpenInventory().getTopInventory();
        return top != null && top.getHolder() instanceof AltarGuiHolder;
    }

    private List<BukkitTask> pendingPluginTasks() {
        return server.getScheduler().getPendingTasks().stream()
                .filter(task -> task.getOwner() == plugin)
                .toList();
    }

    private int countItems(Inventory inventory) {
        int count = 0;
        for (ItemStack item : inventory.getContents()) {
            if (item != null) {
                count += item.getAmount();
            }
        }
        return count;
    }

    /**
     * Issue #22: a shift-click on a GUI slot must be cancelled and the GUI
     * item must stay in the GUI — no transfer into the player inventory.
     */
    @Test
    void shiftClickInGuiSlotIsCancelledAndItemStaysInGui() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Griefer");
        rightClick(player, altarBlock());
        assertTrue(hasAltarGui(player), "precondition: GUI must be open");

        Inventory top = player.getOpenInventory().getTopInventory();
        top.setItem(0, new ItemStack(Material.DIAMOND));
        int playerItemsBefore = countItems(player.getInventory());

        InventoryClickEvent event = new InventoryClickEvent(
                player.getOpenInventory(), InventoryType.SlotType.CONTAINER,
                0, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY);
        server.getPluginManager().callEvent(event);

        assertTrue(event.isCancelled(),
                "shift-clicks in the altar GUI must be cancelled (Fix #22)");
        assertEquals(1, top.getItem(0).getAmount(), "the GUI item must stay in the GUI");
        assertEquals(playerItemsBefore, countItems(player.getInventory()),
                "no item may be transferred into the player inventory");
    }

    /**
     * Issue #22 (leak direction): a shift-click in the player's own
     * inventory (bottom) while the altar GUI is open must also be cancelled,
     * otherwise items could be moved into the GUI. Before the fix the
     * clicked-inventory check returned before {@code setCancelled(true)}.
     */
    @Test
    void shiftClickInPlayerInventoryWhileGuiOpenIsCancelled() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Leaker");
        rightClick(player, altarBlock());
        assertTrue(hasAltarGui(player), "precondition: GUI must be open");

        Inventory bottom = player.getInventory();
        bottom.setItem(0, new ItemStack(Material.DIAMOND));
        Inventory top = player.getOpenInventory().getTopInventory();
        // The GUI already shows the dead player in its slots — the assertion
        // is that the click changes nothing inside the GUI.
        int guiItemsBefore = countItems(top);

        // Raw slot 27 = first slot of the player inventory (bottom) for a
        // 27-slot chest-style view.
        InventoryClickEvent event = new InventoryClickEvent(
                player.getOpenInventory(), InventoryType.SlotType.QUICKBAR,
                27, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY);
        server.getPluginManager().callEvent(event);

        assertTrue(event.isCancelled(),
                "clicks in the player inventory must be cancelled while the GUI is open (Fix #22)");
        assertEquals(1, bottom.getItem(0).getAmount(),
                "the player item must stay in the player inventory");
        assertEquals(guiItemsBefore, countItems(top),
                "no item may be transferred into the altar GUI");
    }

    /**
     * R2-R3-8 (Issue #27, point 5): a {@code InventoryClickEvent} whose
     * inventory holder is NOT an {@link AltarGuiHolder} (e.g. a plain chest
     * GUI) must be ignored entirely — the event must not be cancelled and no
     * altar processing may run.
     */
    @Test
    void clickInForeignGuiWithoutAltarHolderIsLeftUntouched() {
        PlayerMock player = server.addPlayer("Chatter");
        Inventory chest = server.createInventory(null, 9, "Chest");
        player.openInventory(chest);
        assertNotNull(player.getOpenInventory().getTopInventory(),
                "precondition: the chest inventory must be open");
        assertFalse(player.getOpenInventory().getTopInventory().getHolder()
                instanceof AltarGuiHolder, "precondition: no altar holder involved");

        InventoryClickEvent event = new InventoryClickEvent(
                player.getOpenInventory(), InventoryType.SlotType.CONTAINER,
                0, ClickType.LEFT, InventoryAction.PICKUP_ALL);
        server.getPluginManager().callEvent(event);

        assertFalse(event.isCancelled(),
                "a click in a foreign GUI must not be cancelled by AltarListener");
        assertNull(player.nextComponentMessage(),
                "no altar feedback may be sent for a foreign GUI");
    }

    @Test
    void rightClickOnAltarBlockOpensGui() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Priest");

        PlayerInteractEvent event = rightClick(player, altarBlock());

        assertFalse(event.isCancelled(), "a successful GUI open must not cancel the interact");
        assertTrue(hasAltarGui(player), "right-clicking the altar block must open the GUI");
        assertInstanceOf(AltarGuiHolder.class,
                player.getOpenInventory().getTopInventory().getHolder());
        assertEquals(player.getUniqueId(),
                ((AltarGuiHolder) player.getOpenInventory().getTopInventory().getHolder()).getOwnerId(),
                "the GUI holder must belong to the player who opened it");
    }

    @Test
    void rightClickOnForeignBlockMaterialDoesNothing() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Curious");
        Block stone = world.getBlockAt(5, 64, 5);
        stone.setType(Material.STONE);

        PlayerInteractEvent event = rightClick(player, stone);

        assertFalse(event.isCancelled(), "a non-altar block must not be cancelled");
        assertNull(player.nextComponentMessage());
        assertFalse(hasAltarGui(player), "no GUI may open for a non-altar block material");
    }

    /**
     * Issue #24: a right-click on the altar material (e.g. CRYING_OBSIDIAN)
     * at any position other than the registered altar position must NOT open
     * the GUI — the block-material match alone is not sufficient.
     */
    @Test
    void rightClickOnAltarMaterialOutsideAltarPositionDoesNotOpenGui() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Roamer");
        Block deco = world.getBlockAt(40, 64, 40);
        deco.setType(plugin.altarManager().getAltarBlock());

        PlayerInteractEvent event = rightClick(player, deco);

        assertFalse(event.isCancelled(),
                "an interact on a foreign altar-material block must not be cancelled");
        assertNull(player.nextComponentMessage(),
                "no feedback may be sent for a block outside the altar position");
        assertFalse(hasAltarGui(player),
                "no GUI may open outside the registered altar position (Fix #24)");
    }

    @Test
    void rightClickWithoutAltarPermissionIsDenied() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("NoPerm");
        player.addAttachment(plugin, "bossplugin.altar", false);

        PlayerInteractEvent event = rightClick(player, altarBlock());

        assertTrue(event.isCancelled(), "the interact must be cancelled without permission");
        assertEquals(LegacyComponentSerializer.legacySection()
                        .deserialize(plugin.messages().raw("no-permission")),
                player.nextComponentMessage(), "the no-permission message must be sent");
        assertNull(player.nextComponentMessage());
        assertFalse(hasAltarGui(player), "no GUI may open without permission");
    }

    @Test
    void rightClickWithoutRegisteredAltarSendsNotSet() {
        // No setAltarLocation call — the permission check passes (default true),
        // but openGui() must report the missing altar.
        plugin.progressionManager().setTier(1);
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Lost");

        rightClick(player, altarBlock());

        assertEquals(LegacyComponentSerializer.legacySection()
                        .deserialize(plugin.messages().raw("altar.not-set")),
                player.nextComponentMessage(), "the altar.not-set message must be sent");
        assertNull(player.nextComponentMessage());
        assertFalse(hasAltarGui(player), "no GUI may open without a registered altar");
    }

    @Test
    void inventoryCloseCancelsAutoCloseTask() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Closer");

        int baseline = pendingPluginTasks().size();
        rightClick(player, altarBlock());
        assertTrue(hasAltarGui(player), "precondition: GUI must be open");
        assertEquals(baseline + 1, pendingPluginTasks().size(),
                "opening the GUI must schedule the auto-close task");

        server.getPluginManager().callEvent(new InventoryCloseEvent(player.getOpenInventory()));

        assertEquals(baseline, pendingPluginTasks().size(),
                "closing the GUI must cancel the auto-close task (no leaked task)");
    }

    @Test
    void playerQuitCancelsAutoCloseTask() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Leaver");

        int baseline = pendingPluginTasks().size();
        rightClick(player, altarBlock());
        assertTrue(hasAltarGui(player), "precondition: GUI must be open");
        assertEquals(baseline + 1, pendingPluginTasks().size(),
                "opening the GUI must schedule the auto-close task");

        server.getPluginManager().callEvent(new PlayerQuitEvent(player, Component.text("quit"),
                PlayerQuitEvent.QuitReason.DISCONNECTED));

        assertEquals(baseline, pendingPluginTasks().size(),
                "quitting must cancel the auto-close task (no task left behind)");
    }

    @Test
    void reopeningGuiDoesNotStackAutoCloseTasks() {
        setupAltar();
        addDeadPlayer("Victim");
        PlayerMock player = server.addPlayer("Opener");

        int baseline = pendingPluginTasks().size();
        rightClick(player, altarBlock());
        assertTrue(hasAltarGui(player), "precondition: first GUI must be open");
        assertEquals(baseline + 1, pendingPluginTasks().size(),
                "first open must schedule exactly one auto-close task");

        rightClick(player, altarBlock());

        assertEquals(baseline + 1, pendingPluginTasks().size(),
                "re-opening must cancel the previous task, not add a second one");
    }
}

