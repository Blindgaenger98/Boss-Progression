package com.example.bossprogression.util;

import com.example.bossprogression.BossProgressionPlugin;
import com.example.bossprogression.PluginTestBase;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link Messages}: single-pass {@code {placeholder}} substitution,
 * missing-key fallback and raw/plain color handling.
 *
 * <p>The plugin under test loads the real {@code messages.yml} from
 * {@code src/main/resources} via {@code saveDefaultConfig()}, so all
 * expected strings below are the translated ({@code &} → {@code §})
 * forms of the config values.
 */
class MessagesTest extends PluginTestBase {

    private Messages messages() {
        return plugin.messages();
    }

    /**
     * 1+2. A message with (multiple) placeholders is substituted in a single
     * pass. {@code boss-killed.global} contains both {@code {boss}} and
     * {@code {tier}} and must come out fully replaced.
     */
    @Test
    void rawSubstitutesMultiplePlaceholdersInSinglePass() {
        String out = messages().raw("boss-killed.global",
                Map.of("boss", "Wither", "tier", "2"));
        assertEquals(
                "§8[§6BossProgress§8] "
                        + "§6§l[BOSS DEFEATED] §eWither has been slain! "
                        + "Progression advances to Tier §f2§e.",
                out);
    }

    /**
     * 3. A placeholder whose value is NOT in the map is left unchanged in the
     * output (documented single-pass fallback).
     */
    @Test
    void rawLeavesUnknownPlaceholderUnchanged() {
        String out = messages().raw("unknown-player", Map.of("player", "Steve"));
        assertEquals("§8[§6BossProgress§8] §cUnknown player: Steve", out);

        // Only one of the two placeholders of the message is provided:
        String partial = messages().raw("boss-status.next-boss", Map.of("boss", "Wither"));
        assertEquals(
                "§8[§6BossProgress§8] §eNext allowed boss: §fWither §7(Tier {tier})",
                partial);
    }

    /**
     * 4. Regression test for the old order-dependent substitution: a
     * placeholder value that itself looks like {@code {other}} must be
     * inserted verbatim and NOT re-scanned, even if {@code other} is also
     * present in the map.
     */
    @Test
    void rawDoesNotRecurseIntoPlaceholderValues() {
        String out = messages().raw("unknown-player",
                Map.of("player", "{boss}", "boss", "Wither"));
        assertEquals("§8[§6BossProgress§8] §cUnknown player: {boss}", out);
    }

    /**
     * 4b. Issue #36 regression: {@code $} and {@code \} sequences inside
     * placeholder values must be inserted verbatim. {@code Matcher#appendReplacement}
     * would otherwise interpret them as group references / escapes unless the
     * value passes through {@code Matcher#quoteReplacement}.
     */
    @Test
    void substitutionInsertsDollarAndBackslashValuesLiterally() {
        String out = messages().raw("unknown-player", Map.of("player", "a$b\\c"));
        assertEquals("§8[§6BossProgress§8] §cUnknown player: a$b\\c", out);

        // Same guarantee through the placeholder-carrying plain() overload.
        String plain = messages().plain("unknown-player", Map.of("player", "a$b\\c"));
        assertEquals("§cUnknown player: a$b\\c", plain);
    }

    /**
     * 5. Both {@code raw(...)} and {@code plain(...)} translate {@code &}
     * color codes to {@code §}; the documented difference is that {@code raw}
     * prepends the configured prefix while {@code plain} does not (plain is
     * intended for GUI titles / item names).
     */
    @Test
    void rawKeepsPrefixAndColorsWhilePlainHasNoPrefix() {
        String raw = messages().raw("boss-status.current-tier", Map.of("tier", "3"));
        String plain = messages().plain("boss-status.current-tier", Map.of("tier", "3"));

        assertEquals("§8[§6BossProgress§8] §eCurrent tier: §f3", raw);
        assertEquals("§eCurrent tier: §f3", plain);
        assertTrue(raw.startsWith("§8[§6BossProgress§8] "),
                "raw must carry the translated prefix");
    }

    /**
     * 6. Fallback for a key that does not exist in messages.yml: the
     * configured default {@code "&cMissing message: " + key} is used (i.e. the
     * key is echoed, red), still prefixed and color-translated.
     */
    @Test
    void rawFallsBackToMissingMessageForUnknownKey() {
        String out = messages().raw("does.not.exist");
        assertEquals("§8[§6BossProgress§8] §cMissing message: does.not.exist", out);

        String plain = messages().plain("does.not.exist");
        assertEquals("§cMissing message: does.not.exist", plain);
    }

    /**
     * Substitution without placeholders (null or empty map) returns the
     * message verbatim (colors still translated).
     */
    @Test
    void rawWithoutPlaceholdersReturnsUntouchedMessage() {
        assertEquals(
                "§8[§6BossProgress§8] §cThis command can only be used by players.",
                messages().raw("player-only", Map.of()));
        assertEquals(
                "§8[§6BossProgress§8] §cThis command can only be used by players.",
                messages().raw("player-only", null));
    }

    /**
     * Issue #35 regression: value and prefix must be read from the same yaml
     * snapshot. A reload running concurrently must never produce a mixed
     * output (old value + new prefix or vice versa). A reloader thread swaps
     * messages.yml atomically between two versions; every {@code raw(...)}
     * result must match one of the two consistent versions exactly. The
     * assertion can therefore never fail spuriously — it only fails if the
     * two reads come from different snapshots.
     */
    @Test
    void rawNeverMixesValueAndPrefixAcrossConcurrentReload() throws Exception {
        File messagesFile = new File(plugin.getDataFolder(), "messages.yml");
        String oldYaml = "prefix: \"&r[OLD] \"\nrace-key: \"old-value\"\n";
        String newYaml = "prefix: \"&r[NEW] \"\nrace-key: \"new-value\"\n";
        String expectedOld = "\u00a7r[OLD] old-value";
        String expectedNew = "\u00a7r[NEW] new-value";

        swap(messagesFile, oldYaml);
        messages().reload();
        assertEquals(expectedOld, messages().raw("race-key"),
                "precondition: the old yaml version must be active");

        AtomicBoolean reloading = new AtomicBoolean(true);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> reloader = executor.submit(() -> {
            while (reloading.get()) {
                try {
                    swap(messagesFile, newYaml);
                    messages().reload();
                    swap(messagesFile, oldYaml);
                    messages().reload();
                } catch (Exception ignored) {
                    // keep the loop alive on transient IO errors
                }
            }
        });
        try {
            for (int i = 0; i < 20_000; i++) {
                String out = messages().raw("race-key");
                assertTrue(out.equals(expectedOld) || out.equals(expectedNew),
                        "value and prefix must come from the same yaml snapshot, got: " + out);
            }
        } finally {
            reloading.set(false);
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    /** Writes {@code content} to {@code file} via an atomic same-directory move. */
    private static void swap(File file, String content) throws Exception {
        Path target = file.toPath();
        Path scratch = target.resolveSibling("messages-scratch.yml");
        Files.writeString(scratch, content);
        Files.move(scratch, target, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Issue #34 regression: a player that disconnects while the broadcast
     * iteration is in flight must be skipped ({@code isOnline()} guard) —
     * no error is raised and the remaining online players still receive the
     * message; the disconnected player receives nothing.
     */
    @Test
    void broadcastSkipsPlayerThatDisconnectedMidFlight() {
        PlayerMock stayer = server.addPlayer("Stayer");
        PlayerMock leaver = server.addPlayer("Leaver");
        assertTrue(leaver.disconnect(), "precondition: the player must disconnect");
        assertFalse(leaver.isOnline(), "precondition: the disconnected player is no longer online");

        String raw = messages().raw("boss-killed.global",
                Map.of("boss", "Wither", "tier", "1"));
        // Round trip through Component serialization, as the message travels
        // on the wire (see ProgressionManagerTest#advanceBroadcastsGlobalMessage).
        LegacyComponentSerializer legacy = LegacyComponentSerializer.legacySection();
        String expected = legacy.serialize(legacy.deserialize(raw));

        assertDoesNotThrow(() -> messages().broadcast("boss-killed.global",
                Map.of("boss", "Wither", "tier", "1")));

        assertEquals(expected, stayer.nextMessage(),
                "the still-online player must receive the broadcast");
        assertNull(leaver.nextMessage(),
                "the disconnected player must not receive the broadcast");
    }

    /**
     * Issue #34 regression: broadcasting when every player has disconnected
     * must not raise an error (neither overload).
     */
    @Test
    void broadcastWithoutAnyOnlinePlayerDoesNotThrow() {
        PlayerMock player = server.addPlayer("Solo");
        assertTrue(player.disconnect());

        assertDoesNotThrow(() -> messages().broadcast("boss-killed.global"));
        assertDoesNotThrow(() -> messages().broadcast("boss-killed.global",
                Map.of("boss", "Wither", "tier", "1")));
    }
}
