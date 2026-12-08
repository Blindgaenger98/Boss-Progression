package com.example.bossprogression.command;

import com.example.bossprogression.PluginTestBase;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ReviveCommand#onTabComplete}.
 *
 * <p>Issue #30 (review-findings): tab completion must be gated on the
 * {@code bossplugin.revive} permission, consistent with {@code onCommand} -
 * players without the permission receive no suggestions.
 */
class ReviveCommandTest extends PluginTestBase {

    @Test
    void tabCompleteWithoutRevivePermissionReturnsEmptyList() {
        PlayerMock player = server.addPlayer("NoPerm");
        player.addAttachment(plugin, "bossplugin.revive", false);
        // A dead player exists, so suggestions would otherwise be offered.
        PlayerMock fallen = server.addPlayer("Fallen");
        plugin.dataStore().markDead(fallen.getUniqueId());

        List<String> suggestions = new ReviveCommand(plugin)
                .onTabComplete(player, null, "revive", new String[] {""});

        assertTrue(suggestions.isEmpty(),
                "players without bossplugin.revive must get no tab suggestions");
    }

    @Test
    void tabCompleteWithRevivePermissionSuggestsDeadPlayers() {
        PlayerMock player = server.addPlayer("WithPerm");
        player.addAttachment(plugin, "bossplugin.revive", true);
        PlayerMock fallen = server.addPlayer("Fallen");
        plugin.dataStore().markDead(fallen.getUniqueId());

        List<String> suggestions = new ReviveCommand(plugin)
                .onTabComplete(player, null, "revive", new String[] {"F"});

        assertEquals(List.of("Fallen"), suggestions);
    }
}