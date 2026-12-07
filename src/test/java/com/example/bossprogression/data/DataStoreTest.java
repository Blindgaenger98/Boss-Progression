package com.example.bossprogression.data;

import com.example.bossprogression.PluginTestBase;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.scheduler.RepeatingTask;
import org.bukkit.Location;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataStoreTest extends PluginTestBase {

    @Test
    void initialTierIsZeroAndNoDeadPlayers() {
        DataStore store = plugin.dataStore();
        assertEquals(0, store.getCurrentBossTier());
        assertTrue(store.getDeadPlayers().isEmpty());
    }

    @Test
    void tierClampsToZeroMinimum() {
        DataStore store = plugin.dataStore();
        store.setCurrentBossTier(-5);
        assertEquals(0, store.getCurrentBossTier());
        store.setCurrentBossTier(3);
        assertEquals(3, store.getCurrentBossTier());
    }

    @Test
    void deadPlayerTracking() {
        DataStore store = plugin.dataStore();
        PlayerMock player = server.addPlayer("Doomed");
        UUID uuid = player.getUniqueId();

        assertFalse(store.isDead(uuid));
        store.markDead(uuid);
        assertTrue(store.isDead(uuid));

        Set<UUID> dead = store.getDeadPlayers();
        assertNotSame(dead, store.getDeadPlayers(), "getDeadPlayers must return a defensive copy");
        assertTrue(dead.contains(uuid));

        store.markAlive(uuid);
        assertFalse(store.isDead(uuid));
    }

    @Test
    void saveAndReloadRoundTrip() {
        DataStore store = plugin.dataStore();
        store.setCurrentBossTier(2);

        PlayerMock player = server.addPlayer("Fallen");
        store.markDead(player.getUniqueId());

        Location altar = new Location(world, 10.5, 64.0, -20.5, 90.0f, -10.0f);
        store.setAltarLocation(altar);

        store.save();

        // Reload from disk into a fresh store to verify persistence.
        DataStore fresh = new DataStore(plugin);
        fresh.load();

        assertEquals(2, fresh.getCurrentBossTier());
        assertTrue(fresh.isDead(player.getUniqueId()));
        assertNotNull(fresh.getAltarLocation());
        assertEquals(10.5, fresh.getAltarLocation().getX(), 0.001);
        assertEquals(-20.5, fresh.getAltarLocation().getZ(), 0.001);
        assertEquals(90.0f, fresh.getAltarLocation().getYaw(), 0.001);
    }

    @Test
    void nullAltarLocationClearsSavedLocation() {
        DataStore store = plugin.dataStore();
        store.setAltarLocation(new Location(world, 1, 2, 3));
        store.save();

        store.setAltarLocation(null);
        store.save();

        DataStore fresh = new DataStore(plugin);
        fresh.load();
        assertNull(fresh.getAltarLocation());
    }

    @Test
    void firstBootLoadSchedulesAutoSaveTask() throws Exception {
        // On enable (first boot, no data.yml) the initial load() takes the
        // early-return path - it must still schedule the periodic auto-save.
        DataStore store = plugin.dataStore();
        int taskId = readAutoSaveTaskId(store);
        assertTrue(taskId >= 0, "first-boot load() must schedule an auto-save task");
        assertTrue(server.getScheduler().getPendingTasks().stream()
                        .anyMatch(t -> t.getTaskId() == taskId),
                "auto-save task must be pending after first-boot load()");
    }

    @Test
    void secondLoadCancelsPreviousAutoSaveTask() throws Exception {
        // On enable, data.yml does not exist yet, so the initial load() takes
        // the early-return path (which now also schedules a timer). Save first
        // so both explicit loads below exercise the full path that re-registers
        // the auto-save timer.
        DataStore store = plugin.dataStore();
        store.save();

        store.load();
        int firstId = readAutoSaveTaskId(store);
        assertTrue(firstId >= 0, "load() must schedule an auto-save task");

        store.load();
        int secondId = readAutoSaveTaskId(store);
        assertTrue(secondId >= 0, "second load() must schedule an auto-save task");
        assertNotEquals(firstId, secondId, "second load must schedule a fresh task");

        Collection<BukkitTask> pending = server.getScheduler().getPendingTasks();
        long matchingFirst = pending.stream().filter(t -> t.getTaskId() == firstId).count();
        long matchingSecond = pending.stream().filter(t -> t.getTaskId() == secondId).count();
        assertEquals(0, matchingFirst, "previous auto-save task must be cancelled");
        assertEquals(1, matchingSecond, "exactly one auto-save task must be pending");
    }

    @Test
    void rescheduleAutoSaveCancelsOldTaskAndUsesNewInterval() throws Exception {
        // Issue #6: /bossadmin reload changes data.auto-save-minutes, but the
        // already running periodic auto-save task keeps its stale interval
        // unless it is rescheduled.
        DataStore store = plugin.dataStore();
        long defaultPeriod = plugin.configManager().getAutoSaveMinutes() * 20L * 60L;
        RepeatingTask oldTask = findRepeatingTask(readAutoSaveTaskId(store));
        assertNotNull(oldTask, "startup must have scheduled an auto-save task");
        assertEquals(defaultPeriod, oldTask.getPeriod(),
                "initial auto-save task must use the configured interval");

        // Simulate the /bossadmin reload flow: persist the changed value and
        // re-load it into ConfigManager before rescheduling.
        plugin.getConfig().set("data.auto-save-minutes", 3);
        plugin.saveConfig();
        assertTrue(plugin.configManager().load(), "config reload must succeed");
        store.rescheduleAutoSave();

        int newTaskId = readAutoSaveTaskId(store);
        assertNotEquals(oldTask.getTaskId(), newTaskId, "reschedule must schedule a fresh task");
        Collection<BukkitTask> pending = server.getScheduler().getPendingTasks();
        assertEquals(0, pending.stream().filter(t -> t.getTaskId() == oldTask.getTaskId()).count(),
                "old auto-save task must be cancelled");
        assertEquals(1, pending.stream().filter(t -> t.getTaskId() == newTaskId).count(),
                "exactly one auto-save task must be pending");
        assertEquals(3 * 20L * 60L, findRepeatingTask(newTaskId).getPeriod(),
                "new auto-save task must use the reloaded interval");
        assertTrue(oldTask.isCancelled(), "old auto-save task must be marked cancelled");
    }

    @Test
    void corruptDataFileQuarantinesAndUsesDefaults() throws Exception {
        // Overwrite data.yml with invalid binary content (simulating crash corruption).
        Path dataFile = plugin.getDataFile().toPath();
        Files.write(dataFile, "not valid: [unclosed\n  {{{".getBytes());

        // New store + load must not throw.
        DataStore store = new DataStore(plugin);
        store.load();

        // Defaults applied: tier 0, no dead players, no altar.
        assertEquals(0, store.getCurrentBossTier());
        assertTrue(store.getDeadPlayers().isEmpty());
        assertNull(store.getAltarLocation());

        // Original corrupt file moved to a timestamped quarantine backup.
        File quarantine = findQuarantineBackup();
        assertNotNull(quarantine, "corrupt data.yml must be moved to data.yml.corrupt-<timestamp>");

        // A fresh valid data.yml is written with defaults.
        assertTrue(plugin.getDataFile().exists(), "a valid data.yml must be re-created after quarantine");
        byte[] content = Files.readAllBytes(plugin.getDataFile().toPath());
        String yaml = new String(content);
        assertTrue(yaml.contains("current_boss_tier: 0"), "re-created data.yml must contain tier 0");
    }

    @Test
    void corruptDataFileSurvivesShutdownWithSevereLog() throws Exception {
        // Issue #53 regression: a corrupt data.yml must never be overwritten
        // (not even by the final shutdown save) and must produce a SEVERE log.
        byte[] corruptBytes = "current_boss_tier: 7\n  {{{ broken: [".getBytes();
        Path dataFile = plugin.getDataFile().toPath();
        Files.write(dataFile, corruptBytes);

        // Capture the plugin's JUL output to assert the SEVERE log.
        List<LogRecord> logRecords = new ArrayList<>();
        Handler captureHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logRecords.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        java.util.logging.Logger logger = plugin.getLogger();
        logger.addHandler(captureHandler);

        DataStore store = new DataStore(plugin);
        store.load();
        store.shutdown();
        logger.removeHandler(captureHandler);

        // Corrupt original preserved verbatim in the timestamped quarantine.
        File quarantine = findQuarantineBackup();
        assertNotNull(quarantine, "corrupt data.yml must be quarantined to data.yml.corrupt-<timestamp>");
        assertArrayEquals(corruptBytes, Files.readAllBytes(quarantine.toPath()),
                "quarantine backup must contain the original corrupt bytes");
        assertTrue(quarantine.getName().matches("data\\.yml\\.corrupt-\\d{8}-\\d{6}"),
                "quarantine name must be data.yml.corrupt-<timestamp>, was: " + quarantine.getName());

        // SEVERE log emitted for the corruption.
        assertTrue(logRecords.stream().anyMatch(r -> r.getLevel().intValue() >= Level.SEVERE.intValue()),
                "corrupt data.yml must produce a SEVERE log entry");

        // shutdown() wrote fresh defaults to the (now clean) data.yml path.
        assertTrue(plugin.getDataFile().exists());
        assertTrue(new String(Files.readAllBytes(dataFile)).contains("current_boss_tier: 0"));
    }

    @Test
    void corruptQuarantineUsesUniqueTimestampedNames() throws Exception {
        // Two consecutive corruptions must not overwrite each other's backup:
        // the old fixed .bak name with REPLACE_EXISTING lost earlier copies.
        byte[] corruptBytes = "{{{ not yaml".getBytes();
        Path dataFile = plugin.getDataFile().toPath();

        Files.write(dataFile, corruptBytes);
        DataStore first = new DataStore(plugin);
        first.load();

        Files.write(dataFile, corruptBytes);
        DataStore second = new DataStore(plugin);
        second.load();

        try (var stream = Files.list(plugin.getDataFile().getParentFile().toPath())) {
            long backups = stream
                    .filter(p -> p.getFileName().toString().startsWith("data.yml.corrupt-"))
                    .count();
            assertEquals(2, backups, "each corruption event needs its own timestamped backup");
        }
    }

    /** Last quarantine backup matching {@code data.yml.corrupt-*}, or null. */
    private File findQuarantineBackup() {
        File[] matches = plugin.getDataFile().getParentFile().listFiles(
                (dir, name) -> name.startsWith("data.yml.corrupt-"));
        if (matches == null || matches.length == 0) {
            return null;
        }
        // listFiles order is unspecified; pick the most recently modified.
        File latest = matches[0];
        for (File candidate : matches) {
            if (candidate.lastModified() > latest.lastModified()) {
                latest = candidate;
            }
        }
        return latest;
    }

    private static int readAutoSaveTaskId(DataStore store) throws Exception {
        Field field = DataStore.class.getDeclaredField("autoSaveTaskId");
        field.setAccessible(true);
        return field.getInt(store);
    }

    private RepeatingTask findRepeatingTask(int taskId) {
        return server.getScheduler().getPendingTasks().stream()
                .filter(t -> t.getTaskId() == taskId)
                .map(t -> (RepeatingTask) t)
                .findFirst()
                .orElse(null);
    }
}
