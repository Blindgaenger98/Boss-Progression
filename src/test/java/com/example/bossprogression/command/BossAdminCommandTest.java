package com.example.bossprogression.command;

import com.example.bossprogression.PluginTestBase;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.command.CommandResult;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link BossAdminCommand#onCommand} - subcommand {@code reload}.
 *
 * <p>Fix #10 (review-findings): the boolean result of
 * {@code ConfigManager#load()} must be evaluated. On success the admin sees the
 * {@code reloaded} message; on a failed (invalid) config load a failure message
 * ({@code admin.reload-failed}) is sent instead - never a false success.
 */
class BossAdminCommandTest extends PluginTestBase {

    private PlayerMock admin() {
        PlayerMock player = server.addPlayer("Admin");
        player.addAttachment(plugin, "bossplugin.admin", true);
        return player;
    }

    private CommandResult runReload(PlayerMock player) {
        return server.execute("bossadmin", player, "reload");
    }

    @Test
    void reloadWithValidConfigReportsSuccess() {
        PlayerMock player = admin();

        CommandResult result = runReload(player);

        assertEquals(LegacyComponentSerializer.legacySection()
                        .deserialize(plugin.messages().raw("reloaded")),
                result.getSender().nextComponentMessage());
        assertNull(result.getSender().nextComponentMessage());
    }

    @Test
    void reloadWithBrokenConfigReportsFailureNotSuccess() {
        // Corrupt the config on disk: unknown entity-type for a boss tier.
        plugin.getConfig().set("boss-tiers.warden.entity-type", "NOT_AN_ENTITY");
        plugin.saveConfig();

        PlayerMock player = admin();

        CommandResult result = runReload(player);

        assertEquals(LegacyComponentSerializer.legacySection()
                        .deserialize(plugin.messages().raw("admin.reload-failed")),
                result.getSender().nextComponentMessage());
        assertNull(result.getSender().nextComponentMessage()); // no success message may follow the failure message
        // And the previously loaded configuration must still be intact.
        assertFalse(plugin.configManager().getBossTiers().isEmpty());
        assertEquals("WARDEN", String.valueOf(plugin.configManager().getTier(1).entityType()));
    }

    @Test
    void forceReviveSucceedsWithoutReviveItemAndBypassesDeadCheck() {
        // F7: in force mode the dead/self/item checks are bypassed inside
        // ReviveManager, so the only reachable outcomes are SUCCESS or NOT_DEAD
        // (teleport failure). A live target without any revive item must succeed.
        PlayerMock admin = admin();
        PlayerMock target = server.addPlayer("LivingTarget");

        server.execute("bossadmin", admin, "revive", "LivingTarget");

        assertFalse(plugin.dataStore().isDead(target.getUniqueId()),
                "target must be marked alive after a successful force revive");
        // No player-facing message for a successful force revive (log-only path);
        // the only messages are the standard revived announcements from ReviveManager.
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(plugin.messages().raw(
                "permadeath.revived-by", Map.of("player", "LivingTarget"))), admin.nextComponentMessage());
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(plugin.messages().raw(
                "permadeath.revived")), target.nextComponentMessage());
        assertNull(admin.nextComponentMessage());
    }

    @Test
    void forceReviveReportsNotDeadWhenTeleportFails() {
        // F7: the NOT_DEAD case is reachable in force mode via a failed teleport
        // (Fix-12b). Cancel the revive teleport so ReviveManager#revive returns
        // NOT_DEAD without marking the target alive.
        PlayerMock admin = admin();
        PlayerMock target = server.addPlayer("Stranded");
        plugin.dataStore().markDead(target.getUniqueId());
        Listener cancelTeleports = new Listener() {
            @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
            void onTeleport(PlayerTeleportEvent event) {
                event.setCancelled(true);
            }
        };
        server.getPluginManager().registerEvents(cancelTeleports, plugin);

        server.execute("bossadmin", admin, "revive", "Stranded");

        assertTrue(plugin.dataStore().isDead(target.getUniqueId()),
                "a failed teleport must not mark the target alive");
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(plugin.messages().raw(
                "permadeath.self-already-alive", Map.of("player", "Stranded"))), admin.nextComponentMessage());
        assertNull(admin.nextComponentMessage());
    }

    @Test
    void reloadWithMissingBossTiersSectionReportsFailure() {
        // Remove the whole boss-tiers section -> load() must fail.
        plugin.getConfig().set("boss-tiers", null);
        plugin.saveConfig();

        PlayerMock player = admin();

        CommandResult result = runReload(player);

        assertEquals(LegacyComponentSerializer.legacySection()
                        .deserialize(plugin.messages().raw("admin.reload-failed")),
                result.getSender().nextComponentMessage());
        assertNull(result.getSender().nextComponentMessage());
    }

    @Test
    void settierZeroWithoutConfirmDoesNotResetPermadeathState() {
        // Issue #28: an unconfirmed `settier 0` must NOT wipe the dead-player list.
        PlayerMock admin = admin();
        PlayerMock fallen = server.addPlayer("Fallen");
        plugin.dataStore().markDead(fallen.getUniqueId());
        plugin.dataStore().setCurrentBossTier(2);

        CommandResult result = server.execute("bossadmin", admin, "settier", "0");

        assertTrue(plugin.dataStore().isDead(fallen.getUniqueId()),
                "settier 0 without confirmation must not clear the dead-player list");
        assertEquals(2, plugin.dataStore().getCurrentBossTier(),
                "settier 0 without confirmation must not change the tier");
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                        plugin.messages().raw("usage.bossadmin-settier-confirm")),
                admin.nextComponentMessage());
        assertNull(admin.nextComponentMessage());
    }

    @Test
    void settierZeroWithConfirmResetsPermadeathState() {
        // Issue #28: `settier 0 confirm` executes the full reset.
        PlayerMock admin = admin();
        PlayerMock fallen = server.addPlayer("Fallen");
        plugin.dataStore().markDead(fallen.getUniqueId());
        plugin.dataStore().setCurrentBossTier(2);

        CommandResult result = server.execute("bossadmin", admin, "settier", "0", "confirm");

        assertFalse(plugin.dataStore().isDead(fallen.getUniqueId()),
                "confirmed settier 0 must clear the dead-player list");
        assertEquals(0, plugin.dataStore().getCurrentBossTier());
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                        plugin.messages().raw("boss-status.current-tier", Map.of("tier", "0"))),
                admin.nextComponentMessage());
        assertNull(admin.nextComponentMessage());
    }

    @Test
    void settierZeroTabCompletionOffersConfirm() {
        // Issue #28: the third argument of `settier 0` completes to `confirm`.
        PlayerMock admin = admin();

        java.util.List<String> completions = new BossAdminCommand(plugin)
                .onTabComplete(admin, null, "bossadmin", new String[] {"settier", "0", ""});

        assertEquals(java.util.List.of("confirm"), completions);
    }

    @Test
    void reviveFromConsoleReportsPlayerOnlyInsteadOfUnknownPlayer() {
        // Issue #29: the sender-type check must run before the target lookup,
        // so the console receives the clear "player-only" message (before the
        // fix an unknown target name produced a confusing "unknown player"
        // message for console callers).
        CommandResult result = server.executeConsole("bossadmin", "revive", "Ghost");

        assertEquals(LegacyComponentSerializer.legacySection()
                        .deserialize(plugin.messages().raw("player-only")),
                result.getSender().nextComponentMessage());
        assertNull(result.getSender().nextComponentMessage());
    }

    @Test
    void reviveUnknownTargetFromPlayerReportsUnknownPlayer() {
        // Issue #29 (complementary): for a player sender the target lookup
        // still runs and reports the unknown name.
        PlayerMock admin = admin();

        CommandResult result = server.execute("bossadmin", admin, "revive", "Ghost");

        assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                        plugin.messages().raw("unknown-player", Map.of("player", "Ghost"))),
                admin.nextComponentMessage());
        assertNull(admin.nextComponentMessage());
    }

    @Test
    void forceReviveRunsThroughCentralReviveManagerAccessor() {
        // F3: /bossadmin revive must use the central plugin.reviveManager()
        // instance (created once in onEnable) instead of its own ad-hoc one.
        assertNotNull(plugin.reviveManager(),
                "central ReviveManager must be available after onEnable");
        PlayerMock admin = admin();
        PlayerMock target = server.addPlayer("CentralTarget");
        plugin.dataStore().markDead(target.getUniqueId());

        CommandResult result = server.execute("bossadmin", admin, "revive", "CentralTarget");

        assertFalse(plugin.dataStore().isDead(target.getUniqueId()),
                "force revive via the central ReviveManager must mark the target alive");
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(plugin.messages().raw(
                "permadeath.revived-by", Map.of("player", "CentralTarget"))), admin.nextComponentMessage());
        assertNull(admin.nextComponentMessage());
    }
}
