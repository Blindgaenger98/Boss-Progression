package com.example.bossprogression.progression;

import org.mockbukkit.mockbukkit.entity.WardenMock;
import org.mockbukkit.mockbukkit.entity.ZombieMock;
import com.example.bossprogression.BossProgressionPlugin;
import com.example.bossprogression.PluginTestBase;
import com.example.bossprogression.config.BossTier;
import com.example.bossprogression.hook.BossHook;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import io.papermc.paper.registry.keys.DamageTypeKeys;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Item;
import org.bukkit.event.entity.EntityDeathEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MockBukkit 4.x ships no WitherMock/EnderDragonMock, so the boss-death logic
 * is exercised with the WARDEN (config tier 1), the only mockable boss entity.
 */
class BossDeathListenerTest extends PluginTestBase {

    private DamageSource genericKill() {
        DamageType type = server.getRegistry(DamageType.class).getOrThrow(DamageTypeKeys.GENERIC_KILL);
        return DamageSource.builder(type).build();
    }

    /**
     * Kills the warden at a fixed location in the test world and returns the
     * item entities that ended up in the world afterwards.
     */
    private List<Item> kill(WardenMock warden) {
        warden.setLocation(new Location(world, 0, 64, 0));
        server.getPluginManager().callEvent(new EntityDeathEvent(warden, genericKill(), List.of()));
        return List.copyOf(world.getEntitiesByClass(Item.class));
    }

    @Test
    void outOfSequenceWardenDeathIsIgnored() {
        plugin.progressionManager().setTier(1); // WARDEN (tier 1) is no longer the next boss
        WardenMock warden = new WardenMock(server, UUID.randomUUID());

        List<Item> dropped = kill(warden);

        assertEquals(1, plugin.dataStore().getCurrentBossTier(), "Tier must not advance");
        assertTrue(dropped.isEmpty(), "No revive item may be dropped out of sequence");
    }

    @Test
    void inSequenceWardenDeathAdvancesProgression() {
        WardenMock warden = new WardenMock(server, UUID.randomUUID());

        List<Item> dropped = kill(warden);

        assertEquals(1, plugin.dataStore().getCurrentBossTier());
        assertNotNull(plugin.progressionManager().getNextAllowedBoss());
        assertEquals(2, plugin.progressionManager().getNextAllowedBoss().tierNumber());
        assertEquals(1, dropped.size(), "Exactly one revive item must be dropped in sequence");
    }

    @Test
    void inSequenceDeathDropsReviveItemAtBossLocation() {
        BossTier tier1 = plugin.configManager().getTier(1);
        assertNotNull(tier1);
        Material expected = tier1.reviveItem().getMaterial();
        WardenMock warden = new WardenMock(server, UUID.randomUUID());
        Location bossLocation = new Location(world, 0, 64, 0);

        warden.setLocation(bossLocation);
        server.getPluginManager().callEvent(new EntityDeathEvent(warden, genericKill(), List.of()));

        List<Item> dropped = List.copyOf(world.getEntitiesByClass(Item.class));
        assertEquals(1, dropped.size(), "Exactly one item must be dropped");
        assertEquals(expected, dropped.get(0).getItemStack().getType(),
                "Revive item of the defeated tier must be dropped");
        assertEquals(bossLocation.getBlockX(), dropped.get(0).getLocation().getBlockX());
        assertEquals(bossLocation.getBlockY(), dropped.get(0).getLocation().getBlockY());
        assertEquals(bossLocation.getBlockZ(), dropped.get(0).getLocation().getBlockZ());
        assertFalse(plugin.progressionManager().isProgressionComplete());
    }

    @Test
    void nonBossDeathIsIgnored() {
        ZombieMock zombie = new ZombieMock(server, UUID.randomUUID());
        zombie.setLocation(new Location(world, 0, 64, 0));
        server.getPluginManager().callEvent(new EntityDeathEvent(zombie, genericKill(), List.of()));

        assertEquals(0, plugin.dataStore().getCurrentBossTier());
        assertTrue(world.getEntitiesByClass(Item.class).isEmpty());
    }

    @Test
    void reviveItemWithoutDisplayNameDoesNotThrowAndDropsItem() {
        // Override the warden's revive item display name to empty, simulating
        // a config without a display-name and exercising the null/blank fallback.
        plugin.getConfig().set("boss-tiers.warden.revive-item.display-name", "");
        plugin.saveConfig();
        assertTrue(plugin.configManager().load());

        PlayerMock player = server.addPlayer("Watcher");
        WardenMock warden = new WardenMock(server, UUID.randomUUID());

        List<Item> dropped = kill(warden);

        assertEquals(1, dropped.size(), "Revive item must still be dropped without a display name");
        assertEquals(1, plugin.dataStore().getCurrentBossTier(), "Tier must advance");
        assertEquals(Material.SCULK_CATALYST, dropped.get(0).getItemStack().getType());

        // First message: global broadcast from advance(); second: drop message.
        player.nextMessage(); // consume global broadcast
        String dropMsg = player.nextMessage();
        String expected = plugin.messages().raw("boss-killed.drop-message",
                Map.of("item", "SCULK_CATALYST"));
        LegacyComponentSerializer legacy = LegacyComponentSerializer.legacySection();
        assertEquals(legacy.serialize(legacy.deserialize(expected)), dropMsg,
                "Drop message must fall back to the material name");
    }

    @Test
    void dropMessageTranslatesItemNameColorCodesExactlyOnce() {
        // Issue #37: the item display name must not be color-converted a
        // second time inside BossDeathListener — '&' codes are translated
        // exactly once by Messages#raw, and a non-color '&' must survive as
        // a literal '&' (the old replace('&','§') corrupted it to '§').
        plugin.getConfig().set("boss-tiers.warden.revive-item.display-name", "&6Sword & Shield");
        plugin.saveConfig();
        assertTrue(plugin.configManager().load());

        PlayerMock player = server.addPlayer("Watcher");
        WardenMock warden = new WardenMock(server, UUID.randomUUID());

        List<Item> dropped = kill(warden);
        assertEquals(1, dropped.size(), "Revive item must be dropped");

        // First message: global broadcast from advance(); second: drop message.
        player.nextMessage(); // consume global broadcast
        String dropMsg = player.nextMessage();

        String expected = plugin.messages().raw("boss-killed.drop-message",
                Map.of("item", "\u00a76Sword & Shield"));
        LegacyComponentSerializer legacy = LegacyComponentSerializer.legacySection();
        assertEquals(legacy.serialize(legacy.deserialize(expected)), dropMsg,
                "color codes of the item name must be translated exactly once");
        assertTrue(dropMsg.contains("Sword & Shield"),
                "a non-color '&' in the item name must survive untouched");
    }

    @Test
    void hookKillingAnotherBossInsideCallbackAdvancesOnlyOnce() {
        // A hook kills another warden synchronously inside its onBossDeath
        // callback (nested death event). The nested kill legitimately advances
        // the tier once; the outer kill must not advance it a second time.
        WardenMock outer = new WardenMock(server, UUID.randomUUID());
        outer.setLocation(new Location(world, 0, 64, 0));

        boolean[] fired = {false};
        plugin.hookManager().registerHook(new BossHook() {
            @Override
            public String id() {
                return "killer-test";
            }

            @Override
            public void onEnable(BossProgressionPlugin plugin) {
            }

            @Override
            public boolean isBossType(EntityType type) {
                return type == EntityType.WARDEN;
            }

            @Override
            public void onBossDeath(Entity entity, BossTier tier) {
                if (fired[0]) {
                    return;
                }
                fired[0] = true;
                WardenMock nested = new WardenMock(server, UUID.randomUUID());
                nested.setLocation(new Location(world, 1, 64, 1));
                server.getPluginManager().callEvent(
                        new EntityDeathEvent(nested, genericKill(), List.of()));
            }
        });

        server.getPluginManager().callEvent(new EntityDeathEvent(outer, genericKill(), List.of()));

        assertEquals(1, plugin.dataStore().getCurrentBossTier(),
                "Only the nested boss kill may advance the progression");
        assertEquals(1, world.getEntitiesByClass(Item.class).size(),
                "Exactly one revive item must be dropped for one effective kill");
    }
}
