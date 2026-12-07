package com.example.bossprogression.data;

import com.example.bossprogression.BossProgressionPlugin;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Persists runtime state in {@code data.yml}:
 * current boss tier, dead (spectator) players, and the registered altar location.
 * <p>
 * Saves are debounced: a dirty flag schedules a save on the main thread shortly
 * after the last modification, plus a periodic auto-save task.
 */
public final class DataStore {

    private final BossProgressionPlugin plugin;

    private final File file;
    private YamlConfiguration yaml;

    private int currentBossTier = 0;
    private final Set<UUID> deadPlayers = new HashSet<>();
    private Location altarLocation;

    private volatile boolean dirty = false;
    private int autoSaveTaskId = -1;

    /**
     * Set when a corrupt data.yml could not be quarantined (move failed). While
     * true, {@link #save()} refuses to write to the data file so the corrupt
     * original is never overwritten with defaults (Issue #53: data-loss risk).
     */
    private volatile boolean writeBlocked = false;

    public DataStore(BossProgressionPlugin plugin) {
        this.plugin = plugin;
        this.file = plugin.getDataFile();
    }

    /** Loads state from disk. Call once on enable. */
    public void load() {
        if (!file.exists()) {
            // First boot: write default state, but still start the periodic
            // auto-save timer - without this a fresh server would only ever
            // save via the debounced markDirty path.
            rescheduleAutoSave();
            save();
            return;
        }

        boolean corrupted = false;
        try {
            // Use the throwing loadFromString instead of loadConfiguration(Reader):
            // the latter swallows parse exceptions internally, so a corrupt file
            // would silently fall back to an empty config and never trigger the
            // quarantine path below.
            yaml = new YamlConfiguration();
            yaml.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8));
            this.currentBossTier = Math.max(0, yaml.getInt("current_boss_tier", 0));
            this.deadPlayers.clear();
            for (String s : yaml.getStringList("dead_players")) {
                try {
                    deadPlayers.add(UUID.fromString(s));
                } catch (IllegalArgumentException ignored) {
                    plugin.getLogger().warning("Ignoring invalid UUID in data.yml: " + s);
                }
            }

            String worldName = yaml.getString("altar_location.world");
            if (worldName != null) {
                World world = Bukkit.getWorld(worldName);
                if (world != null) {
                    this.altarLocation = new Location(world,
                            yaml.getDouble("altar_location.x"),
                            yaml.getDouble("altar_location.y"),
                            yaml.getDouble("altar_location.z"),
                            (float) yaml.getDouble("altar_location.yaw", 0.0),
                            (float) yaml.getDouble("altar_location.pitch", 0.0));
                }
            }
        } catch (Exception e) {
            // Corrupt data.yml (e.g. written mid-crash): quarantine it to a
            // timestamped backup (data.yml.corrupt-<timestamp>) so no later
            // save can ever overwrite the corrupt original, then start with
            // defaults so the plugin can still boot (Issue #53).
            corrupted = true;
            writeBlocked = false;
            plugin.getLogger().log(Level.SEVERE,
                    "Corrupt data.yml detected - quarantining to a timestamped backup "
                            + "and starting with defaults", e);
            File backup = uniqueQuarantineTarget();
            try {
                // No REPLACE_EXISTING: the timestamped name is unique, and a
                // collision means something unexpected is going on - better to
                // fail loudly below than to overwrite an earlier backup.
                Files.move(file.toPath(), backup.toPath());
                plugin.getLogger().info("Quarantined corrupt data.yml to " + backup);
            } catch (IOException moveFailure) {
                // Worst case: the corrupt file cannot be moved out of the way.
                // Block all further writes so save()/shutdown() can never
                // overwrite the only remaining copy of the user's data.
                writeBlocked = true;
                plugin.getLogger().log(Level.SEVERE,
                        "Failed to quarantine corrupt data.yml to " + backup
                                + " - refusing to overwrite data.yml until the file is fixed manually",
                        moveFailure);
            }
            this.yaml = null;
            this.currentBossTier = 0;
            this.deadPlayers.clear();
            this.altarLocation = null;
        }

        rescheduleAutoSave();

        if (corrupted) {
            // Persist the fresh defaults so a valid data.yml exists again.
            save();
        }

        plugin.getLogger().info(String.format("Loaded data: tier=%d, deadPlayers=%d, altar=%s",
                currentBossTier, deadPlayers.size(),
                altarLocation != null ? altarLocation.getWorld().getName() : "none"));
    }

    /**
     * Builds the unique quarantine target {@code data.yml.corrupt-<timestamp>}
     * for a corrupt data file (Issue #53). The timestamp has second resolution;
     * if a backup with the same name already exists (two corruptions within the
     * same second) a counter suffix is appended. The returned path never exists
     * yet, so quarantining can never overwrite an earlier backup.
     */
    private File uniqueQuarantineTarget() {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        File dir = file.getParentFile();
        File backup = new File(dir, file.getName() + ".corrupt-" + stamp);
        int counter = 1;
        while (backup.exists()) {
            backup = new File(dir, file.getName() + ".corrupt-" + stamp + "-" + counter++);
        }
        return backup;
    }

    /** Writes state to disk synchronously. Safe to call from the main thread only. */
    public synchronized void save() {
        if (writeBlocked) {
            // A corrupt data.yml could not be quarantined (Issue #53): never
            // overwrite the only remaining copy with defaults.
            plugin.getLogger().severe("Skipping data.yml save: a corrupt data.yml could not be "
                    + "quarantined, refusing to overwrite it. Fix or remove the file manually.");
            return;
        }
        if (yaml == null) {
            yaml = new YamlConfiguration();
        }
        yaml.set("current_boss_tier", currentBossTier);
        yaml.set("dead_players", deadPlayers.stream().map(UUID::toString).toList());
        if (altarLocation != null) {
            yaml.set("altar_location.world", altarLocation.getWorld().getName());
            yaml.set("altar_location.x", altarLocation.getX());
            yaml.set("altar_location.y", altarLocation.getY());
            yaml.set("altar_location.z", altarLocation.getZ());
            yaml.set("altar_location.yaw", altarLocation.getYaw());
            yaml.set("altar_location.pitch", altarLocation.getPitch());
        } else {
            yaml.set("altar_location", null);
        }

        try {
            yaml.save(file);
            dirty = false;
        } catch (IOException e) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Failed to save data.yml", e);
        }
    }

    /**
     * (Re)starts the periodic auto-save task with the interval from the
     * current configuration ({@code data.auto-save-minutes}). Cancels any
     * running task first, otherwise every call would leak an extra parallel
     * auto-save timer. Called from both the first-boot and the regular load
     * path (startup), and after a successful configuration reload
     * ({@code /bossadmin reload}) so a changed interval is actually applied
     * - without this the old timer would keep running with the stale interval.
     */
    public void rescheduleAutoSave() {
        if (autoSaveTaskId != -1) {
            Bukkit.getScheduler().cancelTask(autoSaveTaskId);
            autoSaveTaskId = -1;
        }
        int minutes = plugin.configManager().getAutoSaveMinutes();
        autoSaveTaskId = Bukkit.getScheduler().runTaskTimer(plugin, this::save,
                minutes * 20L * 60L, minutes * 20L * 60L).getTaskId();
    }

    /** Marks the store dirty and schedules a debounced save. */
    public void markDirty() {
        dirty = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (dirty) {
                save();
            }
        });
    }

    /**
     * Stops the periodic auto-save task and performs a final synchronous save.
     * Call exactly once on disable (e.g. from {@code BossProgressionPlugin#onDisable});
     * without the task cancel a stale auto-save could overwrite freshly loaded
     * state after a {@code /reload}.
     */
    public void shutdown() {
        if (autoSaveTaskId != -1) {
            Bukkit.getScheduler().cancelTask(autoSaveTaskId);
            autoSaveTaskId = -1;
        }
        save();
    }

    // ---- currentBossTier ----

    public int getCurrentBossTier() {
        return currentBossTier;
    }

    public void setCurrentBossTier(int tier) {
        this.currentBossTier = Math.max(0, tier);
        markDirty();
    }

    // ---- deadPlayers ----

    public Set<UUID> getDeadPlayers() {
        return new HashSet<>(deadPlayers);
    }

    public boolean isDead(UUID uuid) {
        return deadPlayers.contains(uuid);
    }

    public void markDead(UUID uuid) {
        deadPlayers.add(uuid);
        markDirty();
    }

    public void markAlive(UUID uuid) {
        deadPlayers.remove(uuid);
        markDirty();
    }

    /**
     * Removes all dead players. Used on a full tier reset (tier 0): without this,
     * dead players would be stuck - no tier-0 revive item exists and the altar
     * GUI rejects them, leaving them in a dead-end spectator state.
     */
    public void clearDeadPlayers() {
        deadPlayers.clear();
        markDirty();
    }

    // ---- altarLocation ----

    public Location getAltarLocation() {
        return altarLocation;
    }

    public void setAltarLocation(Location location) {
        this.altarLocation = location == null ? null : location.clone();
        markDirty();
    }
}

