package com.example.bossprogression.progression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.bossprogression.PluginTestBase;
import com.example.bossprogression.config.TierType;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.raid.RaidFinishEvent;
import org.bukkit.event.raid.RaidTriggerEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.Raid;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.event.RaidMock;

import java.util.List;
import java.util.Map;

/**
 * Tests for {@link RaidEventListener}: raid trigger gating and raid-finish victory.
 */
class RaidEventListenerTest extends PluginTestBase {

    private static final int RAID_TIER = 4;

    @BeforeEach
    void installNoopPenaltyApplier() {
        // WorldMock does not implement strikeLightningEffect and LivingEntityMock
        // does not implement damage(double, DamageSource); stub both seams.
        plugin.setPenaltyApplier(new PenaltyApplier(plugin) {
            @Override
            void strikeLightning(Player player) {
                // no-op
            }

            @Override
            void applyLightningDamage(Player player, double amount) {
                // no-op
            }
        });
    }

    private void setupRaidTier() {
        plugin.getConfig().set("boss-tiers.town-raid", Map.of(
                "tier", RAID_TIER,
                "type", "RAID",
                "required-raid-waves", 6,
                "revive-item", Map.of(
                        "material", "EMERALD",
                        "pdc-key", "revive",
                        "pdc-value", "tier4")));
        plugin.saveConfig();
        assertTrue(plugin.configManager().load());
    }

    private Raid raidAtCenter() {
        return new RaidMock(1, new org.bukkit.Location(world, 0, 64, 0));
    }

    @Test
    void raidTriggerAllowedWhenRaidTierIsNext() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(RAID_TIER - 1));
        Player player = server.addPlayer("RaidHero");
        player.addPotionEffect(new org.bukkit.potion.PotionEffect(PotionEffectType.BAD_OMEN, 120000, 0));

        Raid raid = raidAtCenter();
        RaidTriggerEvent event = new RaidTriggerEvent(raid, world, player);
        server.getPluginManager().callEvent(event);

        assertFalse(event.isCancelled());
        assertTrue(player.hasPotionEffect(PotionEffectType.BAD_OMEN));
    }

    @Test
    void raidTriggerBlockedWhenRaidTierIsNotNext() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(0));
        Player player = server.addPlayer("RaidHero");
        player.addPotionEffect(new org.bukkit.potion.PotionEffect(PotionEffectType.BAD_OMEN, 120000, 0));

        RaidTriggerEvent event = new RaidTriggerEvent(raidAtCenter(), world, player);
        server.getPluginManager().callEvent(event);

        assertTrue(event.isCancelled());
        assertFalse(player.hasPotionEffect(PotionEffectType.BAD_OMEN));
        assertFalse(player.hasPotionEffect(PotionEffectType.RAID_OMEN));
        assertTrue(player.hasPotionEffect(PotionEffectType.WITHER));
    }

    @Test
    void raidTriggerCancelledUpstreamIsIgnoredByListener() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(0));
        Player player = server.addPlayer("RaidHero");
        player.addPotionEffect(new org.bukkit.potion.PotionEffect(PotionEffectType.BAD_OMEN, 120000, 0));

        // A third-party plugin cancels the trigger first; with ignoreCancelled = true
        // the listener must not run, so no penalty/potion cleanup is applied.
        RaidTriggerEvent event = new RaidTriggerEvent(raidAtCenter(), world, player);
        event.setCancelled(true);
        server.getPluginManager().callEvent(event);

        assertTrue(event.isCancelled());
        assertTrue(player.hasPotionEffect(PotionEffectType.BAD_OMEN),
                "cancelled trigger must not be processed by the listener");
        assertFalse(player.hasPotionEffect(PotionEffectType.WITHER),
                "cancelled trigger must not apply the penalty");
    }

    @Test
    void raidTriggerBlockedButAdminExemptFromPenalty() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(0));
        Player player = server.addPlayer("Admin");
        player.addAttachment(plugin, "bossplugin.admin", true);
        player.addPotionEffect(new org.bukkit.potion.PotionEffect(PotionEffectType.BAD_OMEN, 120000, 0));

        RaidTriggerEvent event = new RaidTriggerEvent(raidAtCenter(), world, player);
        server.getPluginManager().callEvent(event);

        assertTrue(event.isCancelled());
        assertFalse(player.hasPotionEffect(PotionEffectType.WITHER));
    }

    @Test
    void raidFinishBelowWaveThresholdDoesNotAdvance() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(RAID_TIER - 1));
        Player winner = server.addPlayer("RaidHero");

        Raid raid = raidAtCenter();
        raid.setTotalWaves(3);
        server.getPluginManager().callEvent(new RaidFinishEvent(raid, world, List.of(winner)));

        assertEquals(RAID_TIER - 1, plugin.dataStore().getCurrentBossTier());
        assertFalse(winner.getInventory().contains(Material.EMERALD));
    }

    @Test
    void raidFinishAtThresholdAdvancesAndGivesReviveItem() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(RAID_TIER - 1));
        Player winner = server.addPlayer("RaidHero");

        Raid raid = raidAtCenter();
        raid.setTotalWaves(6);
        server.getPluginManager().callEvent(new RaidFinishEvent(raid, world, List.of(winner)));

        assertEquals(RAID_TIER, plugin.dataStore().getCurrentBossTier());

        NamespacedKey pdcKey = new NamespacedKey(plugin, "revive");
        boolean found = false;
        for (ItemStack item : winner.getInventory().getContents()) {
            if (item == null || item.getType() != Material.EMERALD) {
                continue;
            }
            String value = item.getItemMeta().getPersistentDataContainer().get(pdcKey, PersistentDataType.STRING);
            assertNotNull(value);
            if ("tier4".equals(value)) {
                found = true;
            }
        }
        assertTrue(found, "winner inventory should contain the RAID tier revive item with PDC value tier4");
    }

    @Test
    void raidFinishWithNoWinnersDoesNotAdvance() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(RAID_TIER - 1));
        Player player = server.addPlayer("RaidHero");

        Raid raid = raidAtCenter();
        raid.setTotalWaves(6);
        // Lost raid: the boss died without any surviving player - no winners.
        server.getPluginManager().callEvent(new RaidFinishEvent(raid, world, List.of()));

        assertEquals(RAID_TIER - 1, plugin.dataStore().getCurrentBossTier());
        assertFalse(player.getInventory().contains(Material.EMERALD));
    }

    @Test
    void raidFinishIgnoredWhenNextTierIsNotRaid() {
        setupRaidTier();
        assertTrue(plugin.progressionManager().setTier(0));
        Player winner = server.addPlayer("RaidHero");

        Raid raid = raidAtCenter();
        raid.setTotalWaves(6);
        server.getPluginManager().callEvent(new RaidFinishEvent(raid, world, List.of(winner)));

        assertEquals(0, plugin.dataStore().getCurrentBossTier());
        assertFalse(winner.getInventory().contains(Material.EMERALD));
    }

    @Test
    void raidFinishWithReviveItemWithoutDisplayNameDoesNotThrow() {
        setupRaidTier();
        // Override the display name to empty, exercising the null/blank fallback.
        plugin.getConfig().set("boss-tiers.town-raid.revive-item.display-name", "");
        plugin.saveConfig();
        assertTrue(plugin.configManager().load());

        assertTrue(plugin.progressionManager().setTier(RAID_TIER - 1));
        PlayerMock winner = server.addPlayer("RaidHero");

        Raid raid = raidAtCenter();
        raid.setTotalWaves(6);
        server.getPluginManager().callEvent(new RaidFinishEvent(raid, world, List.of(winner)));

        assertEquals(RAID_TIER, plugin.dataStore().getCurrentBossTier());

        // Verify the item is in the inventory with PDC tag.
        NamespacedKey pdcKey = new NamespacedKey(plugin, "revive");
        boolean found = false;
        for (ItemStack item : winner.getInventory().getContents()) {
            if (item == null || item.getType() != Material.EMERALD) continue;
            String value = item.getItemMeta().getPersistentDataContainer().get(pdcKey, PersistentDataType.STRING);
            if ("tier4".equals(value)) found = true;
        }
        assertTrue(found, "Revive item must be delivered without a display name");

        // First message: global broadcast from advance(); second: winner-item message.
        winner.nextMessage(); // consume global broadcast
        String winnerMsg = winner.nextMessage();
        String expected = plugin.messages().raw("raid-cleared.winner-item",
                Map.of("item", "EMERALD"));
        LegacyComponentSerializer legacy = LegacyComponentSerializer.legacySection();
        assertEquals(legacy.serialize(legacy.deserialize(expected)), winnerMsg,
                "Winner message must fall back to the material name");
    }
}
