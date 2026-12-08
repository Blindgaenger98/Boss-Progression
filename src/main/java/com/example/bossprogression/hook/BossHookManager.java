package com.example.bossprogression.hook;

import com.example.bossprogression.BossProgressionPlugin;
import com.example.bossprogression.config.BossTier;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Registry and lifecycle manager for {@link BossHook} implementations.
 *
 * <p>Phase 1 (vanilla only) registers no hooks; this manager is the extension point
 * for Phase 2 (MythicMobs). All hook invocations are guarded so that a failing hook
 * never interrupts core gameplay.</p>
 *
 * <p><b>Thread model (Issue #43):</b> all methods are main-thread-only. The hook
 * list is mutated without synchronization, following the plugin-wide convention
 * that mutable state is only touched from the server main thread (enable/disable,
 * event handlers, command execution). Do not call any method from an async task.</p>
 *
 * <p><b>Logging rule (Issue #50):</b> hook failures are logged consistently -
 * <ul>
 *   <li>{@link Level#SEVERE} when a hook is entirely unavailable: construction
 *       ({@link NoClassDefFoundError} etc.) or {@code onEnable} failures;</li>
 *   <li>{@link Level#WARNING} when a single hook invocation failed during
 *       gameplay but core gameplay continues (spawn veto, death notification,
 *       {@code isBossType} lookup, {@code onDisable} cleanup);</li>
 *   <li>the {@link Throwable} is always passed as the last argument so the
 *       stacktrace is recorded (Issue #42).</li>
 * </ul>
 * </p>
 */
public final class BossHookManager {

    private final BossProgressionPlugin plugin;
    private final List<BossHook> hooks = new ArrayList<>();

    /**
     * Extra hook factories consulted by {@link #discoverAndEnable()}. Production
     * hooks (currently MythicMobs) are discovered via
     * {@code PluginManager#isPluginEnabled(String)}; this list exists as a test
     * seam so lifecycle/discovery behaviour can be exercised without real
     * soft-dependencies (Issue #48/#49).
     */
    private final List<Supplier<BossHook>> hookFactories = new ArrayList<>();

    public BossHookManager(BossProgressionPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Test seam (package-private): adds a hook factory consulted during
     * {@link #discoverAndEnable()} (Issue #48).
     */
    void addHookFactory(Supplier<BossHook> factory) {
        hookFactories.add(factory);
    }

    /**
     * Discovers and enables all available hooks based on installed plugins.
     *
     * <p>Hook construction happens inside a {@code try/catch(Throwable)} guard
     * (Issue #40): a constructor that fails - e.g. with a
     * {@link NoClassDefFoundError} because a soft-dependency's classes are
     * missing at runtime - logs a warning and skips that hook instead of
     * breaking plugin bootstrap.</p>
     */
    public void discoverAndEnable() {
        PluginManager pm = plugin.getServer().getPluginManager();

        List<Supplier<BossHook>> candidates = new ArrayList<>(hookFactories);
        if (pm.isPluginEnabled("MythicMobs")) {
            candidates.add(MythicMobsHook::new);
        }
        // Future hooks: check other soft-depends here.

        for (Supplier<BossHook> factory : candidates) {
            BossHook hook;
            try {
                hook = factory.get();
            } catch (Throwable t) {
                // Issue #40: construction failure must never break bootstrap.
                // SEVERE per the Issue #50 rule: the hook is entirely unavailable.
                plugin.getLogger().log(Level.SEVERE,
                        "Failed to construct boss hook; skipping it.", t);
                continue;
            }
            addHook(hook);
        }

        for (BossHook hook : hooks) {
            try {
                hook.onEnable(plugin);
                plugin.getLogger().info("Enabled boss hook: " + hook.id());
            } catch (Throwable t) {
                plugin.getLogger().log(Level.SEVERE,
                        "Failed to enable boss hook " + hook.id() + ".", t);
            }
        }
    }

    /**
     * Adds a hook unless one with the same {@link BossHook#id()} is already
     * registered (Issue #41: idempotency - a double registration must not
     * produce duplicate veto/callback invocations).
     *
     * @return {@code true} if the hook was added, {@code false} if a hook with
     *         the same id was already registered.
     */
    private boolean addHook(BossHook hook) {
        for (BossHook existing : hooks) {
            if (existing.id().equals(hook.id())) {
                plugin.getLogger().warning("Boss hook '" + hook.id()
                        + "' is already registered; ignoring duplicate registration.");
                return false;
            }
        }
        hooks.add(hook);
        return true;
    }

    /** Test seam (package-private): number of registered hooks (Issue #41/#49). */
    int hookCount() {
        return hooks.size();
    }

    public void disableAll() {
        for (BossHook hook : hooks) {
            try {
                hook.onDisable();
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Error disabling boss hook " + hook.id() + ".", t);
            }
        }
        hooks.clear();
    }

    /**
     * Registers an additional hook at runtime (used by tests to inject fakes;
     * production hooks are discovered in {@link #discoverAndEnable()}).
     *
     * <p>Idempotent (Issue #41): registering a hook whose
     * {@link BossHook#id()} is already registered is a no-op (logged as a
     * warning), so double registration cannot cause duplicate veto or callback
     * invocations.</p>
     */
    public void registerHook(BossHook hook) {
        addHook(hook);
    }

    /**
     * @return the first hook that claims the given entity type, if any.
     *
     * <p><b>Phase-2 extension point (Issue #44):</b> this lookup is the deliberate
     * selection point for hook-specific behaviour - e.g. resolving which third-party
     * integration owns a custom entity type, or routing per-hook queries. Phase 2
     * integrations should hang their behaviour off this method (via
     * {@link BossHook#isBossType}) instead of having the core call hook code
     * directly, keeping the "one broken hook never breaks core" invariant.</p>
     */
    public Optional<BossHook> hookFor(EntityType type) {
        for (BossHook hook : hooks) {
            try {
                if (hook.isBossType(type)) {
                    return Optional.of(hook);
                }
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Hook " + hook.id() + " threw on isBossType.", t);
            }
        }
        return Optional.empty();
    }

    /**
     * @return {@code true} if any hook vetoes the spawn of the given boss entity.
     *
     * <p>Vetoes are OR-aggregated across all hooks. Because every hook receives
     * the {@link BossTier} context, tier-conditional ("config-tier-only") vetoes
     * are reachable without an API change: a hook simply returns {@code true}
     * only for the tiers it wants to block (Phase-2 design note, Issue #51).</p>
     */
    public boolean anyVetoSpawn(Entity entity, BossTier tier) {
        for (BossHook hook : hooks) {
            try {
                if (hook.isBossType(entity.getType()) && hook.onBossSpawn(entity, tier)) {
                    return true;
                }
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Hook " + hook.id() + " threw on boss spawn.", t);
            }
        }
        return false;
    }

    /** Notifies all hooks that a boss entity died. */
    public void onBossDeath(Entity entity, BossTier tier) {
        for (BossHook hook : hooks) {
            try {
                if (hook.isBossType(entity.getType())) {
                    hook.onBossDeath(entity, tier);
                }
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Hook " + hook.id() + " threw on boss death.", t);
            }
        }
    }

    public boolean hasHooks() {
        return !hooks.isEmpty();
    }
}
