package com.example.bossprogression;

import com.example.bossprogression.data.DataStore;
import com.example.bossprogression.progression.StructureEventListener;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockbukkit.mockbukkit.scheduler.ScheduledTask;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lifecycle coverage for the {@code /reload} data-loss fix: disabling the plugin
 * must cancel the periodic auto-save task (via
 * {@link com.example.bossprogression.data.DataStore#shutdown()}) so a stale
 * auto-save cannot overwrite a freshly loaded {@code data.yml}, and the final
 * save must persist the current tier.
 *
 * <p>Note on setup: on a fresh install {@code DataStore#load} takes its
 * early-return path (file missing) and never schedules the auto-save timer.
 * Disabling and re-enabling the plugin therefore simulates a real second boot:
 * with {@code data.yml} present, {@code load()} starts the timer.
 */
class PluginLifecycleTest extends PluginTestBase {

    @Test
    void onDisableCancelsAutoSaveTaskAndPersistsData() {
        // Fresh (first) load: data.yml is created, but no auto-save timer runs.
        server.getPluginManager().disablePlugin(plugin);

        // Second boot (as after /reload): data.yml exists, so DataStore#load
        // schedules the auto-save timer. Paper's JavaPlugin#setEnabled(true)
        // invokes onEnable() itself, so a single call re-runs the whole startup.
        plugin.setEnabled(true);

        // Identify the periodic tasks by their origin instead of counting them
        // (Issue #55): the auto-save timer's runnable is a DataStore method
        // reference, the structure poll task's a StructureEventListener one.
        // Adding or removing unrelated plugin-owned tasks no longer breaks
        // this test, while the two invariants it actually checks stay covered.
        List<BukkitTask> pending = pendingPluginTasks();
        assertTrue(pending.stream().anyMatch(t -> runnableOriginatesFrom(t, DataStore.class)),
                "the DataStore auto-save timer must be pending after (re)enable");
        assertTrue(pending.stream().anyMatch(t -> runnableOriginatesFrom(t, StructureEventListener.class)),
                "the StructureEventListener structure-poll task must be pending after (re)enable");

        // Mutate state the way gameplay would, then disable (the /reload path).
        plugin.dataStore().setCurrentBossTier(3);
        server.getPluginManager().disablePlugin(plugin);

        // No plugin-owned task may remain pending: auto-save timer, poll task and
        // the dirty-save task scheduled by markDirty are all cancelled.
        assertTrue(pendingPluginTasks().isEmpty(),
                "expected no pending scheduler tasks owned by the plugin after onDisable");

        // Data must survive the reload: the final save in DataStore#shutdown wrote tier 3.
        File dataFile = plugin.getDataFile();
        assertTrue(dataFile.exists(), "data.yml must exist after the final save in onDisable");
        YamlConfiguration reloaded = YamlConfiguration.loadConfiguration(dataFile);
        assertEquals(3, reloaded.getInt("current_boss_tier", -1),
                "final save in shutdown must persist the current tier");
    }

    /**
     * Issue #54: the onEnable error path. A config.yml that fails
     * {@link com.example.bossprogression.config.ConfigManager#load()}
     * validation must make onEnable log a severe error, disable the plugin
     * and run the null-guarded onDisable - which on a never-successfully-
     * enabled first boot faces all-null managers - without throwing.
     *
     * <p>Setup note: {@link PluginTestBase} loads an already-enabled, healthy
     * plugin, so a failed FIRST boot is simulated by (1) disabling the healthy
     * instance, (2) resetting the manager fields to the null state a
     * never-enabled plugin has (reflective field reset - the pragmatic
     * approach already used by the registerCommand test below) and
     * (3) overwriting config.yml with a config that fails validation before
     * re-enabling. Paper's {@code setEnabled} propagates exceptions thrown
     * from onEnable/onDisable, so a surviving call proves the null-guards held.
     */
    @Test
    void invalidConfigDisablesPluginAndOnDisableSurvivesNullManagers() throws Exception {
        // Stop the healthy instance created by setUpMock ...
        server.getPluginManager().disablePlugin(plugin);

        // ... and reset to the field state of a plugin whose onEnable never
        // succeeded: every manager is null, exactly as on a first boot.
        for (String field : new String[] {"dataStore", "progressionManager", "penaltyApplier",
                "hardmodeManager", "structureEventListener", "altarManager", "reviveManager",
                "hookManager"}) {
            Field f = BossProgressionPlugin.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(plugin, null);
        }

        // An empty 'boss-tiers' section fails ConfigManager#load validation.
        // (Paper 26.x has no JavaPlugin#getConfigFile(); the path is the one
        // ConfigManager#load itself reads.) The data folder is a per-test
        // MockBukkit temp directory, so the corrupted config never leaks into
        // other tests.
        Files.writeString(new File(plugin.getDataFolder(), "config.yml").toPath(),
                "boss-tiers: {}\n");

        List<LogRecord> records = captureLogs(() ->
                // onEnable: configManager.load() -> false -> disablePlugin(this)
                // -> null-guarded onDisable -> return.
                plugin.setEnabled(true));

        assertFalse(plugin.isEnabled(),
                "the plugin must end disabled when its configuration is invalid");
        assertTrue(records.stream().anyMatch(r ->
                        r.getLevel().intValue() >= Level.SEVERE.intValue()
                                && String.valueOf(r.getMessage()).contains("Invalid configuration")),
                "a severe log entry about the invalid configuration must be emitted");

        // Direct, explicit coverage of the null-guarded onDisable: every
        // manager is still null (onEnable returned before creating any), so
        // calling it again must not raise.
        assertDoesNotThrow(plugin::onDisable,
                "onDisable must survive a failed first boot with null managers");
    }

    @Test
    void commandRegistrationFailureIsLoggedWhenCommandMissingFromPluginYml() throws Exception {
        // F2: a missing plugin.yml entry used to fail registration silently.
        // registerCommand is private and all four declared commands exist in
        // plugin.yml, so the test invokes the private method reflectively with a
        // name that is not declared - the pragmatic approach for covering the
        // failure path (documented deviation).
        List<LogRecord> records = captureLogs(() -> {
            Method registerCommand = BossProgressionPlugin.class
                    .getDeclaredMethod("registerCommand", String.class, TabExecutor.class);
            registerCommand.setAccessible(true);
            registerCommand.invoke(plugin, "definitely-missing-command", null);
        });

        assertTrue(records.stream().anyMatch(r ->
                        r.getLevel().intValue() >= Level.SEVERE.intValue()
                                && String.valueOf(r.getMessage()).contains("definitely-missing-command")),
                "a severe log entry naming the missing command must be emitted");
    }

    @Test
    void reviveManagerIsAvailableThroughCentralAccessorAfterOnEnable() {
        // F3: the ReviveManager is created once in onEnable and exposed through
        // the bare-method accessor instead of being re-instantiated per command.
        assertNotNull(plugin.reviveManager(), "the central ReviveManager must be instantiated in onEnable");
        assertSame(plugin.reviveManager(), plugin.reviveManager(),
                "the accessor must return the stable instance created in onEnable");
        assertNotNull(plugin.reviveManager().validator(),
                "the central manager must expose its revive item validator");
    }

    private List<BukkitTask> pendingPluginTasks() {
        return server.getScheduler().getPendingTasks().stream()
                .filter(task -> task.getOwner() == plugin)
                .toList();
    }

    /**
     * True when the task's runnable is a lambda/method reference declared in
     * the given class. MockBukkit's {@link ScheduledTask} exposes the
     * runnable, and lambda classes are named {@code <enclosingClass>$$Lambda...},
     * so the runnable's class name identifies its origin. This lets tests
     * assert on specific tasks (Issue #55) instead of on the exact number of
     * pending plugin tasks.
     */
    private static boolean runnableOriginatesFrom(BukkitTask task, Class<?> origin) {
        if (!(task instanceof ScheduledTask scheduled) || scheduled.getRunnable() == null) {
            return false;
        }
        return scheduled.getRunnable().getClass().getName().startsWith(origin.getName() + "$$");
    }

    /** Runs {@code action} with a temporary log handler attached and returns all captured records. */
    private List<LogRecord> captureLogs(Executable action) {
        List<LogRecord> records = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
                // no-op
            }

            @Override
            public void close() {
                // no-op
            }
        };
        Logger logger = plugin.getLogger();
        logger.addHandler(capture);
        try {
            action.execute();
        } catch (Throwable t) {
            // A failing action is a test failure; surface it with the handler
            // already removed (the helper itself declares no checked exception).
            throw new AssertionError("the logged action failed", t);
        } finally {
            logger.removeHandler(capture);
        }
        return records;
    }
}
