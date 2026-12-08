package com.example.bossprogression.revive;

import com.example.bossprogression.PluginTestBase;
import com.example.bossprogression.config.BossTier;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.world.WorldMock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReviveManagerTest extends PluginTestBase {

    private ReviveManager manager() {
        return new ReviveManager(plugin);
    }

    private PlayerMock addDeadPlayer(String name) {
        PlayerMock player = server.addPlayer(name);
        plugin.dataStore().markDead(player.getUniqueId());
        return player;
    }

    private ItemStack reviveItem() {
        plugin.progressionManager().setTier(1);
        BossTier tier1 = plugin.configManager().getTier(1);
        assertNotNull(tier1);
        return tier1.reviveItem().createItem(plugin, 1);
    }

    @Test
    void singleItemReviveSucceedsAndClearsSlot() {
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Healer");
        actor.getInventory().setItem(0, reviveItem());

        ReviveManager.ReviveResult result =
                manager().revive(victim, actor, actor.getLocation(), false);

        assertEquals(ReviveManager.ReviveResult.SUCCESS, result);
        assertFalse(plugin.dataStore().isDead(victim.getUniqueId()));
        // The consumed item must be gone from the real inventory.
        assertNull(actor.getInventory().getItem(0));
        assertNull(actor.getInventory().getStorageContents()[0]);
    }

    @Test
    void secondReviveWithoutItemFailsWithNoItem() {
        PlayerMock victim1 = addDeadPlayer("VictimOne");
        PlayerMock victim2 = addDeadPlayer("VictimTwo");
        PlayerMock actor = server.addPlayer("Healer");
        actor.getInventory().setItem(0, reviveItem());

        assertEquals(ReviveManager.ReviveResult.SUCCESS,
                manager().revive(victim1, actor, actor.getLocation(), false));
        assertNull(actor.getInventory().getItem(0));

        // No item left — the second revive must not succeed.
        assertEquals(ReviveManager.ReviveResult.NO_ITEM,
                manager().revive(victim2, actor, actor.getLocation(), false));
        assertTrue(plugin.dataStore().isDead(victim2.getUniqueId()));
    }

    @Test
    void forceReviveWithoutItemSucceedsAndDoesNotConsume() {
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Admin");
        actor.getInventory().setItem(0, new ItemStack(Material.STONE));

        ReviveManager.ReviveResult result =
                manager().revive(victim, actor, actor.getLocation(), true);

        assertEquals(ReviveManager.ReviveResult.SUCCESS, result);
        assertFalse(plugin.dataStore().isDead(victim.getUniqueId()));
        // Nothing was consumed (only a stone in the inventory anyway).
        ItemStack stone = actor.getInventory().getItem(0);
        assertNotNull(stone);
        assertEquals(Material.STONE, stone.getType());
    }

    @Test
    void reviveAppliesBuffsAndRestoresVitals() {
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Healer");
        actor.getInventory().setItem(0, reviveItem());

        ReviveManager.ReviveResult result =
                manager().revive(victim, actor, actor.getLocation(), false);

        assertEquals(ReviveManager.ReviveResult.SUCCESS, result);
        assertEquals(GameMode.SURVIVAL, victim.getGameMode());
        double maxHealth = victim.getAttribute(Attribute.MAX_HEALTH).getValue();
        assertEquals(maxHealth, victim.getHealth(), 0.01);
        assertEquals(20, victim.getFoodLevel());
        assertEquals(0, victim.getFireTicks());

        PotionEffect regeneration = victim.getPotionEffect(PotionEffectType.REGENERATION);
        assertNotNull(regeneration);
        assertEquals(10 * 20, regeneration.getDuration());
        assertEquals(1, regeneration.getAmplifier());

        PotionEffect speed = victim.getPotionEffect(PotionEffectType.SPEED);
        assertNotNull(speed);
        assertEquals(5 * 20, speed.getDuration());
        assertEquals(0, speed.getAmplifier());
    }

    @Test
    void reviveTeleportsTargetToDestination() {
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Healer");
        actor.getInventory().setItem(0, reviveItem());
        Location destination = new Location(world, 10, 64, 10);

        ReviveManager.ReviveResult result =
                manager().revive(victim, actor, destination, false);

        assertEquals(ReviveManager.ReviveResult.SUCCESS, result);
        assertFalse(plugin.dataStore().isDead(victim.getUniqueId()));
        assertEquals(destination.getWorld(), victim.getLocation().getWorld());
        assertEquals(destination.getBlockX(), victim.getLocation().getBlockX());
        assertEquals(destination.getBlockY(), victim.getLocation().getBlockY());
        assertEquals(destination.getBlockZ(), victim.getLocation().getBlockZ());
    }

    @Test
    void resolveDestinationUsesAltarWhenTargetSharesWorld() {
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Healer");
        plugin.dataStore().setAltarLocation(new Location(world, 5, 65, 5));

        Location destination = manager().resolveDestination(victim, actor);

        assertEquals(world, destination.getWorld());
        assertEquals(5, destination.getBlockX());
        assertEquals(65, destination.getBlockY());
        assertEquals(5, destination.getBlockZ());
    }

    @Test
    void resolveDestinationFallsBackToActorWhenInDifferentWorld() {
        PlayerMock victim = addDeadPlayer("Victim");
        WorldMock otherWorld = server.addSimpleWorld("other");
        victim.teleport(otherWorld.getSpawnLocation());
        PlayerMock actor = server.addPlayer("Healer");
        plugin.dataStore().setAltarLocation(new Location(world, 5, 65, 5));

        Location destination = manager().resolveDestination(victim, actor);

        assertEquals(actor.getLocation().getWorld(), destination.getWorld());
        assertEquals(actor.getLocation().getBlockX(), destination.getBlockX());
        assertEquals(actor.getLocation().getBlockZ(), destination.getBlockZ());
    }

    /**
     * R2-R3-7 (Issue #27, point 3): a revive item that lives exclusively on
     * the actor's cursor does not count — the dry check scans storage
     * contents only, so the revive fails with NO_ITEM. This complements
     * {@code ReviveItemValidatorTest#consumeOneIgnoresItemOnlyOnCursor} by
     * covering the wiring through {@link ReviveManager#revive}: no partial
     * side effect (the victim is not teleported and stays dead).
     */
    @Test
    void cursorOnlyReviveItemDoesNotCount() {
        PlayerMock victim = addDeadPlayer("Victim");
        PlayerMock actor = server.addPlayer("Healer");
        // The revive item lives exclusively on the cursor, storage stays empty.
        actor.setItemOnCursor(reviveItem());
        Location victimBefore = victim.getLocation().clone();

        ReviveManager.ReviveResult result =
                manager().revive(victim, actor, new Location(world, 10, 64, 10), false);

        assertEquals(ReviveManager.ReviveResult.NO_ITEM, result);
        assertTrue(plugin.dataStore().isDead(victim.getUniqueId()),
                "a cursor-only revive item must not revive the target");
        // No partial side effect: the victim was not teleported ...
        assertEquals(victimBefore.getX(), victim.getLocation().getX());
        assertEquals(victimBefore.getY(), victim.getLocation().getY());
        assertEquals(victimBefore.getZ(), victim.getLocation().getZ());
        // ... and the cursor item is untouched.
        assertNotNull(actor.getItemOnCursor());
        assertEquals(1, actor.getItemOnCursor().getAmount());
    }

    @Test
    void failedTeleportDoesNotConsumeItemAndPlayerStaysDead() {
        PlayerMock victim = addDeadPlayer("Victim");
        victim.setGameMode(GameMode.SPECTATOR); // a real ghost is a spectator
        PlayerMock actor = server.addPlayer("Healer");
        actor.getInventory().setItem(0, reviveItem());
        Location destination = new Location(world, 10, 64, 10);

        // Simulate a failed teleport (e.g. invalid altar location) by cancelling
        // the PlayerTeleportEvent.
        Listener canceller = new Listener() {
            @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
            void onTeleport(PlayerTeleportEvent event) {
                if (event.getPlayer().getUniqueId().equals(victim.getUniqueId())) {
                    event.setCancelled(true);
                }
            }
        };
        server.getPluginManager().registerEvents(canceller, plugin);

        ReviveManager.ReviveResult result =
                manager().revive(victim, actor, destination, false);

        // Teleport failed: no revival, player still dead, and the revive item
        // must NOT have been consumed (Issue #21).
        assertEquals(ReviveManager.ReviveResult.NOT_DEAD, result);
        assertTrue(plugin.dataStore().isDead(victim.getUniqueId()));
        // No partial side effect: the ghost must still be a spectator.
        assertEquals(GameMode.SPECTATOR, victim.getGameMode(),
                "game mode must stay spectator when the teleport fails");
        ItemStack remaining = actor.getInventory().getItem(0);
        assertNotNull(remaining, "the revive item must be intact after a failed teleport");
        assertEquals(Material.SCULK_CATALYST, remaining.getType());
        assertEquals(1, remaining.getAmount());
    }
}
