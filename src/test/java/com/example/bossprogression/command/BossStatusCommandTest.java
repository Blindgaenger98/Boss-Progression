package com.example.bossprogression.command;

import com.example.bossprogression.PluginTestBase;
import com.example.bossprogression.config.BossTier;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.command.TabCompleter;
import org.bukkit.command.TabExecutor;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.command.CommandResult;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link BossStatusCommand}.
 *
 * <p>Fix-12j F8 (variant b): {@code /boss} shows the global progression state
 * only (there is no per-boss detail query in {@code ProgressionManager}), so
 * {@code onTabComplete} offers no suggestions in any case; the {@code plugin.yml}
 * usage line was reduced to {@code /<command>} to match.
 *
 * <p>Issue #31: the former {@code bossplugin.status} branch inside
 * {@code onTabComplete} was dead code (every path returned the empty list)
 * and has been removed - the real permission gate lives in {@code onCommand}.
 */
class BossStatusCommandTest extends PluginTestBase {

    /** The executor/tab-completer registered for /boss by the plugin's onEnable. */
    private TabExecutor bossCommand() {
        TabCompleter completer = plugin.getCommand("boss").getTabCompleter();
        if (!(completer instanceof TabExecutor executor)) {
            throw new IllegalStateException("boss tab completer is not a TabExecutor: " + completer);
        }
        return executor;
    }

    @Test
    void tabCompleteWithoutStatusPermissionReturnsEmptyList() {
        PlayerMock player = server.addPlayer("NoPerm");
        player.addAttachment(plugin, "bossplugin.status", false);

        List<String> suggestions = bossCommand().onTabComplete(player, null, "boss", new String[0]);

        // Issue #31: /boss has no suggestions regardless of permission.
        assertTrue(suggestions.isEmpty());
    }

    @Test
    void tabCompleteWithStatusPermissionReturnsEmptyList() {
        PlayerMock player = server.addPlayer("WithPerm");
        player.addAttachment(plugin, "bossplugin.status", true);

        List<String> suggestions = bossCommand().onTabComplete(player, null, "boss", new String[0]);

        // /boss takes no arguments - variant (b): no suggestions even with permission.
        assertTrue(suggestions.isEmpty());
    }

    @Test
    void playerWithoutStatusPermissionReceivesOnlyNoPermissionMessage() {
        PlayerMock player = server.addPlayer("NoPerm");
        player.addAttachment(plugin, "bossplugin.status", false);

        CommandResult result = server.execute("boss", player, new String[0]);

        assertEquals(LegacyComponentSerializer.legacySection()
                        .deserialize(plugin.messages().raw("no-permission")),
                result.getSender().nextComponentMessage());
        assertNull(result.getSender().nextComponentMessage());
    }

    @Test
    void playerWithStatusPermissionSeesProgressionState() {
        PlayerMock player = server.addPlayer("WithPerm");
        player.addAttachment(plugin, "bossplugin.status", true);

        CommandResult result = server.execute("boss", player, new String[0]);

        int tier = plugin.progressionManager().getCurrentTier();
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                        plugin.messages().raw("boss-status.current-tier", Map.of("tier", String.valueOf(tier)))),
                result.getSender().nextComponentMessage());

        BossTier next = plugin.progressionManager().getNextAllowedBoss();
        if (plugin.progressionManager().isProgressionComplete()) {
            assertEquals(LegacyComponentSerializer.legacySection()
                            .deserialize(plugin.messages().raw("boss-status.all-completed")),
                    result.getSender().nextComponentMessage());
        } else {
            assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                            plugin.messages().raw("boss-status.next-boss",
                                    Map.of("boss", next.displayName(), "tier", String.valueOf(next.tierNumber())))),
                    result.getSender().nextComponentMessage());
        }
        assertNull(result.getSender().nextComponentMessage());
    }

    @Test
    void reviveItemWithoutDisplayNameFallsBackToMaterialName() {
        // Issue #20: a blank revive-item display-name used to flow a null into
        // Map.of("item", ...) in BossStatusCommand -> NPE. The status output
        // must fall back to the material name instead.
        PlayerMock player = server.addPlayer("NoDisplayName");
        player.addAttachment(plugin, "bossplugin.status", true);

        plugin.getConfig().set("boss-tiers.warden.revive-item.display-name", "");
        plugin.saveConfig();
        assertTrue(plugin.configManager().load());
        assertTrue(plugin.progressionManager().setTier(1));

        CommandResult result = server.execute("boss", player, new String[0]);

        assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                        plugin.messages().raw("boss-status.current-tier", Map.of("tier", "1"))),
                result.getSender().nextComponentMessage());
        BossTier next = plugin.progressionManager().getNextAllowedBoss();
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                        plugin.messages().raw("boss-status.next-boss",
                                Map.of("boss", next.displayName(), "tier", String.valueOf(next.tierNumber())))),
                result.getSender().nextComponentMessage());
        assertEquals(LegacyComponentSerializer.legacySection().deserialize(
                        plugin.messages().raw("boss-status.revive-item", Map.of("item", "SCULK_CATALYST"))),
                result.getSender().nextComponentMessage());
        assertNull(result.getSender().nextComponentMessage());
    }

    @Test
    void commandWorksWithoutExplicitPermissionAttachment() {
        // Issue #31 (optional test from the finding): bossplugin.status defaults
        // to true in plugin.yml, so a player without any explicit attachment can
        // use /boss - the onCommand gate only fires on an explicit denial.
        PlayerMock player = server.addPlayer("DefaultPerm");

        CommandResult result = server.execute("boss", player, new String[0]);

        int tier = plugin.progressionManager().getCurrentTier();
        String expectedFirst = LegacyComponentSerializer.legacySection().deserialize(
                plugin.messages().raw("boss-status.current-tier", Map.of("tier", String.valueOf(tier)))).toString();
        assertEquals(expectedFirst, result.getSender().nextComponentMessage().toString());
    }

    @Test
    void onCommandIgnoresArguments() {
        // Separate players: both executions share the server, and each
        // CommandResult asserts against its own player's message queue.
        PlayerMock withArgs = server.addPlayer("WithArgs");
        withArgs.addAttachment(plugin, "bossplugin.status", true);
        PlayerMock withoutArgs = server.addPlayer("WithoutArgs");
        withoutArgs.addAttachment(plugin, "bossplugin.status", true);

        server.execute("boss", withArgs, new String[]{"status"});
        server.execute("boss", withoutArgs, new String[0]);

        int tier = plugin.progressionManager().getCurrentTier();
        String expectedFirst = LegacyComponentSerializer.legacySection().deserialize(
                plugin.messages().raw("boss-status.current-tier", Map.of("tier", String.valueOf(tier)))).toString();
        // Same first message regardless of arguments - args are not interpreted.
        assertEquals(expectedFirst, withArgs.nextComponentMessage().toString());
        assertEquals(expectedFirst, withoutArgs.nextComponentMessage().toString());
    }
}
