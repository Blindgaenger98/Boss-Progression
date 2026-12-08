package com.example.bossprogression.hook;

import com.example.bossprogression.BossProgressionPlugin;
import com.example.bossprogression.PluginTestBase;
import com.example.bossprogression.config.BossTier;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.WardenMock;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Fix-12h (F1): every hook invocation - including {@code isBossType} - must be
 * wrapped in the manager's try/catch(Throwable) guards, so a throwing hook can
 * never interrupt core gameplay (hooks are soft-depends).
 */
class BossHookManagerTest extends PluginTestBase {

    /** Hook whose {@code isBossType} always throws - simulates a crashing soft-dependency. */
    private static final class ThrowingHook implements BossHook {
        @Override
        public String id() {
            return "throwing-test";
        }

        @Override
        public void onEnable(BossProgressionPlugin plugin) {
            // no-op
        }

        @Override
        public boolean isBossType(org.bukkit.entity.EntityType type) {
            throw new IllegalStateException("simulated hook crash");
        }
    }

    /** Hook that claims WARDEN entities (and vetoes their spawn). */
    private static final class ClaimingHook implements BossHook {
        @Override
        public String id() {
            return "claiming-test";
        }

        @Override
        public void onEnable(BossProgressionPlugin plugin) {
            // no-op
        }

        @Override
        public boolean isBossType(org.bukkit.entity.EntityType type) {
            return type == org.bukkit.entity.EntityType.WARDEN;
        }

        @Override
        public boolean onBossSpawn(org.bukkit.entity.Entity entity, BossTier tier) {
            return true;
        }
    }

    /** Hook that claims WARDEN and throws in both onBossSpawn and onBossDeath (Issue #46). */
    private static final class CallbackThrowingHook implements BossHook {
        @Override
        public String id() {
            return "callback-throwing-test";
        }

        @Override
        public void onEnable(BossProgressionPlugin plugin) {
            // no-op
        }

        @Override
        public boolean isBossType(org.bukkit.entity.EntityType type) {
            return type == org.bukkit.entity.EntityType.WARDEN;
        }

        @Override
        public boolean onBossSpawn(org.bukkit.entity.Entity entity, BossTier tier) {
            throw new IllegalStateException("simulated spawn crash");
        }

        @Override
        public void onBossDeath(org.bukkit.entity.Entity entity, BossTier tier) {
            throw new IllegalStateException("simulated death crash");
        }
    }

    /**
     * Runs {@code action} with an in-memory handler attached to the plugin logger
     * and returns the captured {@link java.util.logging.LogRecord}s.
     */
    private java.util.List<java.util.logging.LogRecord> captureLogs(Runnable action) {
        java.util.List<java.util.logging.LogRecord> records = new java.util.ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        java.util.logging.Logger logger = plugin.getLogger();
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
        }
        return records;
    }

    private BossTier tier1() {
        return plugin.configManager().getTier(1);
    }

    @Test
    void hookForReturnsClaimingHook() {
        ClaimingHook hook = new ClaimingHook();
        plugin.hookManager().registerHook(hook);

        Optional<BossHook> found = plugin.hookManager().hookFor(org.bukkit.entity.EntityType.WARDEN);

        assertFalse(found.isEmpty(), "the claiming hook must be found for WARDEN");
        assertSame(hook, found.get());
    }

    /** Hook that claims WARDEN but never vetoes; records spawn/death callbacks (Issues #45-#47). */
    private static final class RecordingHook implements BossHook {
        boolean spawnCalled;
        boolean deathCalled;

        @Override
        public String id() {
            return "recording-test";
        }

        @Override
        public void onEnable(BossProgressionPlugin plugin) {
            // no-op
        }

        @Override
        public boolean isBossType(org.bukkit.entity.EntityType type) {
            return type == org.bukkit.entity.EntityType.WARDEN;
        }

        @Override
        public boolean onBossSpawn(org.bukkit.entity.Entity entity, BossTier tier) {
            spawnCalled = true;
            return false;
        }

        @Override
        public void onBossDeath(org.bukkit.entity.Entity entity, BossTier tier) {
            deathCalled = true;
        }
    }

    @Test
    void anyVetoSpawnReturnsTrueWhenHookVetoes() {
        // Issue #45: positive veto path - the OR-aggregated veto must block.
        plugin.hookManager().registerHook(new ClaimingHook());
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        assertTrue(plugin.hookManager().anyVetoSpawn(warden, tier1()),
                "a hook returning true from onBossSpawn must veto the spawn");
    }

    @Test
    void anyVetoSpawnReturnsFalseWhenHookDoesNotVeto() {
        // Issue #45 (control): a claiming hook that does not veto must not block,
        // but its onBossSpawn must still be invoked.
        RecordingHook hook = new RecordingHook();
        plugin.hookManager().registerHook(hook);
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        assertFalse(plugin.hookManager().anyVetoSpawn(warden, tier1()),
                "a non-vetoing hook must not block the spawn");
        assertTrue(hook.spawnCalled, "onBossSpawn must be invoked for a claimed entity");
    }

    @Test
    void hookForCatchesThrowingIsBossType() {
        // F1: isBossType ran outside the guard before the fix; a throwing hook
        // must now be swallowed (and logged) instead of propagating to the caller.
        plugin.hookManager().registerHook(new ThrowingHook());

        Optional<BossHook> found = assertDoesNotThrow(
                () -> plugin.hookManager().hookFor(org.bukkit.entity.EntityType.WARDEN),
                "a hook throwing in isBossType must not propagate out of hookFor");

        assertFalse(found.isPresent(), "a crashed hook must not claim any entity type");
    }

    @Test
    void anyVetoSpawnCatchesThrowingIsBossType() {
        // F1: the isBossType check was outside the try/catch; a throwing hook
        // must be caught so spawn handling can continue.
        plugin.hookManager().registerHook(new ThrowingHook());
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        boolean veto = assertDoesNotThrow(
                () -> plugin.hookManager().anyVetoSpawn(warden, tier1()),
                "a hook throwing in isBossType must not propagate out of anyVetoSpawn");

        assertFalse(veto, "a crashed hook must not veto the spawn");
    }

    @Test
    void registerHookIsIdempotentByHookId() {
        // Issue #41: double registration must not create duplicate entries
        // (which would cause duplicate veto/callback invocations).
        ClaimingHook hook = new ClaimingHook();
        plugin.hookManager().registerHook(hook);
        plugin.hookManager().registerHook(hook);                       // same instance
        plugin.hookManager().registerHook(new ClaimingHook());        // same id, new instance

        assertEquals(1, plugin.hookManager().hookCount(),
                "a hook id may only be registered once");
    }

    @Test
    void discoverAndEnableIsIdempotent() {
        // Issue #41: calling discoverAndEnable twice must not duplicate hooks.
        plugin.hookManager().addHookFactory(ClaimingHook::new);

        plugin.hookManager().discoverAndEnable();
        plugin.hookManager().discoverAndEnable();

        assertEquals(1, plugin.hookManager().hookCount(),
                "discovery must be idempotent - no duplicate hook entries");
    }

    @Test
    void discoverAndEnableSkipsHookWhoseConstructionFails() {
        // Issue #40/#48: hook construction used to run outside any guard, so a
        // NoClassDefFoundError (e.g. soft-dependency classes missing at runtime)
        // broke plugin bootstrap. Discovery must survive and skip the hook.
        plugin.hookManager().addHookFactory(() -> {
            throw new NoClassDefFoundError("simulated missing dependency");
        });

        assertDoesNotThrow(
                () -> plugin.hookManager().discoverAndEnable(),
                "a failing hook constructor must not propagate out of discoverAndEnable");
        assertFalse(plugin.hookManager().hasHooks(),
                "the hook whose construction failed must not be registered");
        assertTrue(plugin.isEnabled(), "the plugin must remain enabled after a hook construction failure");
    }

    @Test
    void onBossDeathCatchesThrowingIsBossType() {
        // F1: same guard gap as in anyVetoSpawn, for the death path.
        plugin.hookManager().registerHook(new ThrowingHook());
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        assertDoesNotThrow(
                () -> plugin.hookManager().onBossDeath(warden, tier1()),
                "a hook throwing in isBossType must not propagate out of onBossDeath");
    }

    @Test
    void anyVetoSpawnContinuesLoopAfterThrowingHook() {
        // Issue #47: a throwing hook must not break iteration over the remaining
        // hooks - the recording hook after it still has to be invoked.
        plugin.hookManager().registerHook(new ThrowingHook());
        RecordingHook recording = new RecordingHook();
        plugin.hookManager().registerHook(recording);
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        boolean veto = assertDoesNotThrow(
                () -> plugin.hookManager().anyVetoSpawn(warden, tier1()),
                "a throwing hook must not propagate out of anyVetoSpawn");

        assertFalse(veto, "no remaining hook vetoes in this setup");
        assertTrue(recording.spawnCalled,
                "the loop must continue past a throwing hook and invoke later hooks");
    }

    @Test
    void anyVetoSpawnAggregatesOrVetoAcrossHookList() {
        // Issue #47: OR-veto aggregation - a throwing hook first must not
        // suppress a later hook's veto.
        plugin.hookManager().registerHook(new ThrowingHook());
        plugin.hookManager().registerHook(new ClaimingHook());
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        assertTrue(assertDoesNotThrow(
                        () -> plugin.hookManager().anyVetoSpawn(warden, tier1())),
                "a veto from any hook in the list must win (OR semantics)");
    }

    @Test
    void onBossDeathContinuesLoopAfterThrowingHook() {
        // Issue #47: same continuity guarantee for the death notification path.
        plugin.hookManager().registerHook(new ThrowingHook());
        RecordingHook recording = new RecordingHook();
        plugin.hookManager().registerHook(recording);
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        assertDoesNotThrow(
                () -> plugin.hookManager().onBossDeath(warden, tier1()),
                "a throwing hook must not propagate out of onBossDeath");

        assertTrue(recording.deathCalled,
                "the loop must continue past a throwing hook and notify later hooks");
    }

    @Test
    void anyVetoSpawnCatchesThrowingOnBossSpawnAndLogsWarning() {
        // Issue #46: the guard must also cover exceptions thrown by the hook
        // callback itself (not only isBossType), and log a WARNING with the
        // throwable so core spawn handling continues.
        plugin.hookManager().registerHook(new CallbackThrowingHook());
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        java.util.List<java.util.logging.LogRecord> logs = captureLogs(() -> {
            boolean veto = assertDoesNotThrow(
                    () -> plugin.hookManager().anyVetoSpawn(warden, tier1()),
                    "a hook throwing in onBossSpawn must not propagate out of anyVetoSpawn");
            assertFalse(veto, "a crashed hook must not veto the spawn");
        });

        assertTrue(logs.stream().anyMatch(r -> r.getLevel() == java.util.logging.Level.WARNING
                        && r.getThrown() instanceof IllegalStateException),
                "a WARNING with the hook throwable must be logged");
    }

    @Test
    void onBossDeathCatchesThrowingOnBossDeathAndLogsWarning() {
        // Issue #46: same guard coverage for the death callback path.
        plugin.hookManager().registerHook(new CallbackThrowingHook());
        WardenMock warden = new WardenMock(server, java.util.UUID.randomUUID());

        java.util.List<java.util.logging.LogRecord> logs = captureLogs(
                () -> assertDoesNotThrow(
                        () -> plugin.hookManager().onBossDeath(warden, tier1()),
                        "a hook throwing in onBossDeath must not propagate out of onBossDeath"));

        assertTrue(logs.stream().anyMatch(r -> r.getLevel() == java.util.logging.Level.WARNING
                        && r.getThrown() instanceof IllegalStateException),
                "a WARNING with the hook throwable must be logged");
    }
}
