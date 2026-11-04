package com.example.bossprogression.config;

import com.example.bossprogression.PluginTestBase;
import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the atomic reload guarantee of {@link ConfigManager#load()}.
 *
 * <p>Fix #10 (review-findings): a failed reload must NOT leave a hybrid state
 * (e.g. a new boss-tier list combined with a stale altar config). Every part
 * is parsed and validated before anything is published; on failure the
 * previously loaded configuration must be fully retained.
 */
class ConfigManagerTest extends PluginTestBase {

    @Test
    void failedReloadWithLateFailingPartKeepsPreviousConfigurationUnchanged() {
        // Baseline: valid default config (tier 1 = WARDEN, altar = CRYING_OBSIDIAN).
        assertEquals(EntityType.WARDEN, plugin.configManager().getTier(1).entityType());
        assertEquals(Material.CRYING_OBSIDIAN, plugin.configManager().getAltarConfig().getAltarBlock());

        // Corrupt two different parts at once:
        // 1) a VALID but different entity type -> boss-tiers parsing succeeds,
        // 2) an INVALID altar block            -> altar parsing fails.
        // With a non-atomic reload this would produce a hybrid state
        // (new boss tiers + old altar config).
        plugin.getConfig().set("boss-tiers.warden.entity-type", "WITHER");
        plugin.getConfig().set("altar.block", "NOT_A_BLOCK");
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on the invalid altar block");

        // No hybrid state: the previously loaded values are retained.
        assertEquals(EntityType.WARDEN, plugin.configManager().getTier(1).entityType());
        assertEquals(3, plugin.configManager().getBossTiers().size());
        assertEquals(Material.CRYING_OBSIDIAN, plugin.configManager().getAltarConfig().getAltarBlock());
    }

    @Test
    void failedReloadWithEarlyFailingPartKeepsLaterPartsUnchanged() {
        // Baseline values.
        assertEquals(EntityType.WITHER, plugin.configManager().getTier(2).entityType());
        assertEquals(Material.CRYING_OBSIDIAN, plugin.configManager().getAltarConfig().getAltarBlock());

        // Change the altar to a VALID but different block and corrupt a boss tier
        // (which is parsed BEFORE the altar). The altar change must NOT be picked up.
        plugin.getConfig().set("altar.block", "OBSIDIAN");
        plugin.getConfig().set("boss-tiers.wither.entity-type", "NOT_AN_ENTITY");
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on the invalid entity type");

        // Boss tiers retained from the previous load ...
        assertEquals(EntityType.WITHER, plugin.configManager().getTier(2).entityType());
        // ... and the valid-but-new altar value must NOT have been applied.
        assertEquals(Material.CRYING_OBSIDIAN, plugin.configManager().getAltarConfig().getAltarBlock());
    }

    @Test
    void successfulReloadPublishesAllPartsTogether() {
        // Change two independent parts at once: a valid new entity type for
        // tier 1 (GHAST is unused by any other tier) and a valid new altar block.
        plugin.getConfig().set("boss-tiers.warden.entity-type", "GHAST");
        plugin.getConfig().set("altar.block", "OBSIDIAN");
        plugin.saveConfig();

        assertTrue(plugin.configManager().load(), "load must succeed for a fully valid config");

        // Both parts must be published together in the same step.
        assertEquals(EntityType.GHAST, plugin.configManager().getTier(1).entityType());
        assertEquals(Material.OBSIDIAN, plugin.configManager().getAltarConfig().getAltarBlock());
    }

    @Test
    void duplicateEntityTypeAcrossTiersCausesLoadToFailKeepingPreviousConfiguration() {
        // Baseline: distinct entity types per tier (WARDEN, WITHER, ENDER_DRAGON).
        assertEquals(EntityType.ENDER_DRAGON, plugin.configManager().getTier(3).entityType());
        assertEquals(3, plugin.configManager().getBossTiers().size());

        // Make tier 3 reuse tier 1's entity type.
        plugin.getConfig().set("boss-tiers.dragon.entity-type", "WARDEN");
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on a duplicate entity-type");

        // Previously loaded configuration retained unchanged.
        assertEquals(3, plugin.configManager().getBossTiers().size());
        assertEquals(EntityType.ENDER_DRAGON, plugin.configManager().getTier(3).entityType());
    }

    @Test
    void duplicateEntityTypeThrowsIaeNamingBothTiers() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        setTier(cfg, "alpha", 1, "ENDER_DRAGON");
        setTier(cfg, "beta", 2, "ENDER_DRAGON");

        Method loadBossTiers = ConfigManager.class.getDeclaredMethod("loadBossTiers", FileConfiguration.class);
        loadBossTiers.setAccessible(true);
        InvocationTargetException ex = assertThrows(
                InvocationTargetException.class, () -> loadBossTiers.invoke(plugin.configManager(), cfg));

        assertInstanceOf(IllegalArgumentException.class, ex.getCause());
        String message = ex.getCause().getMessage();
        assertTrue(message.contains("tier 1"), "message must name the first tier: " + message);
        assertTrue(message.contains("tier 2"), "message must name the second tier: " + message);
        assertTrue(message.contains("ENDER_DRAGON"), "message must name the entity type: " + message);
    }

    @Test
    void blockedBossEntityTypesCauseIae() throws Exception {
        // PLAYER/ARMOR_STAND/ITEM must never be allowed as a boss entity type:
        // the spawn guard would veto against players, and ITEM has no death
        // semantics.
        Method loadBossTiers = ConfigManager.class.getDeclaredMethod("loadBossTiers", FileConfiguration.class);
        loadBossTiers.setAccessible(true);

        for (String blocked : new String[] {"PLAYER", "ARMOR_STAND", "ITEM"}) {
            YamlConfiguration cfg = new YamlConfiguration();
            setTier(cfg, "alpha", 1, blocked);

            InvocationTargetException ex = assertThrows(
                    InvocationTargetException.class,
                    () -> loadBossTiers.invoke(plugin.configManager(), cfg),
                    "loadBossTiers must reject blocked entity-type " + blocked);

            assertInstanceOf(IllegalArgumentException.class, ex.getCause());
            String message = ex.getCause().getMessage();
            assertTrue(message.contains(blocked), "message must name the blocked entity type: " + message);
            assertTrue(message.contains("alpha"), "message must name the tier key: " + message);
        }
    }

    private void setTier(YamlConfiguration cfg, String key, int tier, String entityType) {
        cfg.set("boss-tiers." + key + ".tier", tier);
        cfg.set("boss-tiers." + key + ".entity-type", entityType);
        cfg.set("boss-tiers." + key + ".revive-item.material", "BLAZE_ROD");
        cfg.set("boss-tiers." + key + ".revive-item.pdc-key", "revive");
    }

    @Test
    void tierGapCausesLoadToFailKeepingPreviousConfiguration() {
        // Baseline: contiguous tiers 1..3.
        assertEquals(EntityType.ENDER_DRAGON, plugin.configManager().getTier(3).entityType());
        assertEquals(3, plugin.configManager().getBossTiers().size());

        // Introduce a gap: tiers become 1, 2, 4.
        plugin.getConfig().set("boss-tiers.dragon.tier", 4);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on a tier gap");

        // Previously loaded configuration retained unchanged.
        assertEquals(3, plugin.configManager().getBossTiers().size());
        assertEquals(EntityType.ENDER_DRAGON, plugin.configManager().getTier(3).entityType());
    }

    @Test
    void negativeCustomModelDataCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("boss-tiers.warden.revive-item.custom-model-data", -1);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on a negative custom-model-data");

        // Previously loaded configuration retained unchanged.
        assertEquals(EntityType.WARDEN, plugin.configManager().getTier(1).entityType());
        assertEquals(1001, plugin.configManager().getTier(1).reviveItem().getCustomModelData());
    }

    @Test
    void outOfRangeCustomModelDataCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("boss-tiers.warden.revive-item.custom-model-data", 70000);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on a custom-model-data > 65535");

        // Previously loaded configuration retained unchanged.
        assertEquals(EntityType.WARDEN, plugin.configManager().getTier(1).entityType());
        assertEquals(1001, plugin.configManager().getTier(1).reviveItem().getCustomModelData());
    }

    @Test
    void boundaryCustomModelDataValuesAreAcceptedOnReload() {
        plugin.getConfig().set("boss-tiers.warden.revive-item.custom-model-data", 0);
        plugin.saveConfig();

        assertTrue(plugin.configManager().load(), "load must succeed for custom-model-data 0");
        assertEquals(0, plugin.configManager().getTier(1).reviveItem().getCustomModelData());

        plugin.getConfig().set("boss-tiers.warden.revive-item.custom-model-data", 65535);
        plugin.saveConfig();

        assertTrue(plugin.configManager().load(), "load must succeed for custom-model-data 65535");
        assertEquals(65535, plugin.configManager().getTier(1).reviveItem().getCustomModelData());
    }

    @Test
    void emptyPdcKeyCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("boss-tiers.warden.revive-item.pdc-key", "");
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on an empty pdc-key");

        // Previously loaded configuration retained unchanged.
        assertEquals(EntityType.WARDEN, plugin.configManager().getTier(1).entityType());
    }

    @Test
    void validPdcKeyIsAcceptedOnReload() {
        plugin.getConfig().set("boss-tiers.warden.revive-item.pdc-key", "valid_key");
        plugin.saveConfig();

        assertTrue(plugin.configManager().load(), "load must succeed for a valid pdc-key");
    }

    @Test
    void zeroEffectDurationTicksCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.effect-duration-ticks", 0);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on effect-duration-ticks <= 0");

        // Previously loaded configuration retained unchanged.
        assertEquals(100, plugin.configManager().getPenaltyConfig().getEffectDurationTicks());
    }

    @Test
    void negativeEffectDurationTicksCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.effect-duration-ticks", -1);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on negative effect-duration-ticks");

        assertEquals(100, plugin.configManager().getPenaltyConfig().getEffectDurationTicks());
    }

    @Test
    void radiusBelowOneCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.radius", 0.5);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on penalty radius < 1");

        assertEquals(16.0, plugin.configManager().getPenaltyConfig().getRadius(), 0.0);
    }

    @Test
    void radiusAboveHundredCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.radius", 101.0);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on penalty radius > 100");

        assertEquals(16.0, plugin.configManager().getPenaltyConfig().getRadius(), 0.0);
    }

    @Test
    void negativeAmplifierCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.wither-amplifier", -1);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on negative wither-amplifier");

        assertEquals(1, plugin.configManager().getPenaltyConfig().getWitherAmplifier());
    }

    @Test
    void amplifierAbove255CausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.slowness-amplifier", 256);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on slowness-amplifier > 255");

        assertEquals(3, plugin.configManager().getPenaltyConfig().getSlownessAmplifier());
    }

    @Test
    void negativeLightningDamagePercentCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.lightning-damage-percent", -1.0);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on negative lightning-damage-percent");

        assertEquals(25.0, plugin.configManager().getPenaltyConfig().getLightningDamagePercent(), 0.0);
    }

    @Test
    void lightningDamagePercentAboveHundredCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("penalty.lightning-damage-percent", 100.1);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail on lightning-damage-percent > 100");

        assertEquals(25.0, plugin.configManager().getPenaltyConfig().getLightningDamagePercent(), 0.0);
    }

    @Test
    void boundaryPenaltyValuesAreAcceptedOnReload() {
        plugin.getConfig().set("penalty.radius", 1.0);
        plugin.getConfig().set("penalty.wither-amplifier", 0);
        plugin.getConfig().set("penalty.slowness-amplifier", 255);
        plugin.getConfig().set("penalty.effect-duration-ticks", 1);
        plugin.getConfig().set("penalty.lightning-damage-percent", 100.0);
        plugin.saveConfig();

        assertTrue(plugin.configManager().load(), "load must succeed for boundary penalty values");
        assertEquals(1.0, plugin.configManager().getPenaltyConfig().getRadius(), 0.0);
        assertEquals(0, plugin.configManager().getPenaltyConfig().getWitherAmplifier());
        assertEquals(255, plugin.configManager().getPenaltyConfig().getSlownessAmplifier());
        assertEquals(1, plugin.configManager().getPenaltyConfig().getEffectDurationTicks());
        assertEquals(100.0, plugin.configManager().getPenaltyConfig().getLightningDamagePercent(), 0.0);
    }

    @Test
    void corruptYamlCausesLoadToFailKeepingPreviousConfiguration() throws Exception {
        File config = new File(plugin.getDataFolder(), "config.yml");
        Files.writeString(config.toPath(), "boss-tiers: [unclosed");

        assertFalse(plugin.configManager().load(), "load must fail on a corrupt config.yml");

        // Previously loaded configuration retained unchanged.
        assertEquals(3, plugin.configManager().getBossTiers().size());
    }

    @Test
    void failedReloadLogsSevereMessage() throws Exception {
        // R2-R1-3: a failed reload must be reported via a SEVERE log record.
        List<LogRecord> records = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        plugin.getLogger().addHandler(handler);
        try {
            File config = new File(plugin.getDataFolder(), "config.yml");
            Files.writeString(config.toPath(), "boss-tiers: [unclosed");

            assertFalse(plugin.configManager().load(), "load must fail on a corrupt config.yml");
        } finally {
            plugin.getLogger().removeHandler(handler);
        }

        assertTrue(
                records.stream().anyMatch(r -> r.getLevel() == Level.SEVERE
                        && r.getMessage() != null && r.getMessage().contains("Configuration reload failed")),
                "a failed reload must produce a SEVERE log record naming the failure, got: "
                        + records.stream().map(LogRecord::getMessage).toList());
    }

    @Test
    void corruptYamlRecoveryReloadsValidConfiguration() throws Exception {
        File config = new File(plugin.getDataFolder(), "config.yml");
        Files.writeString(config.toPath(), "boss-tiers: [unclosed");

        assertFalse(plugin.configManager().load(), "load must fail on a corrupt config.yml");
        assertEquals(3, plugin.configManager().getBossTiers().size());

        // Restore a valid file (Paper's reloadConfig() leaves an empty cache
        // after a parse failure, so saveConfig() cannot restore the defaults).
        Files.delete(config.toPath());
        plugin.saveDefaultConfig();

        assertTrue(plugin.configManager().load(), "load must succeed once the file is valid again");
        assertEquals(EntityType.ENDER_DRAGON, plugin.configManager().getTier(3).entityType());
    }

    @Test
    void missingBossTiersSectionCausesLoadToFailKeepingPreviousConfiguration() {
        plugin.getConfig().set("boss-tiers", null);
        plugin.saveConfig();

        assertFalse(plugin.configManager().load(), "load must fail when the 'boss-tiers' section is missing");

        // Previously loaded configuration retained unchanged.
        assertEquals(3, plugin.configManager().getBossTiers().size());
        assertEquals(EntityType.WARDEN, plugin.configManager().getTier(1).entityType());
    }

    @Test
    void nonPositiveTierNumberCausesIaeNamingTierKey() throws Exception {
        Method loadBossTiers = ConfigManager.class.getDeclaredMethod("loadBossTiers", FileConfiguration.class);
        loadBossTiers.setAccessible(true);

        for (int tier : new int[] {0, -1}) {
            YamlConfiguration cfg = new YamlConfiguration();
            setTier(cfg, "alpha", tier, "ENDER_DRAGON");

            InvocationTargetException ex = assertThrows(
                    InvocationTargetException.class,
                    () -> loadBossTiers.invoke(plugin.configManager(), cfg),
                    "loadBossTiers must reject tier number " + tier);

            assertInstanceOf(IllegalArgumentException.class, ex.getCause());
            String message = ex.getCause().getMessage();
            assertTrue(message.contains("alpha"), "message must name the tier key: " + message);
            assertTrue(message.contains("tier"), "message must mention the tier requirement: " + message);
        }
    }

    @Test
    void duplicateTierNumbersCauseIae() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        setTier(cfg, "alpha", 1, "ENDER_DRAGON");
        setTier(cfg, "beta", 1, "WITHER");

        Method loadBossTiers = ConfigManager.class.getDeclaredMethod("loadBossTiers", FileConfiguration.class);
        loadBossTiers.setAccessible(true);
        InvocationTargetException ex = assertThrows(
                InvocationTargetException.class, () -> loadBossTiers.invoke(plugin.configManager(), cfg));

        assertInstanceOf(IllegalArgumentException.class, ex.getCause());
        assertTrue(ex.getCause().getMessage().contains("duplicate tier numbers"),
                "message must describe the duplicate tier numbers: " + ex.getCause().getMessage());
    }

    @Test
    void unknownReviveItemMaterialCausesIae() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        setTier(cfg, "alpha", 1, "ENDER_DRAGON");
        cfg.set("boss-tiers.alpha.revive-item.material", "NOT_A_MATERIAL");

        Method loadBossTiers = ConfigManager.class.getDeclaredMethod("loadBossTiers", FileConfiguration.class);
        loadBossTiers.setAccessible(true);
        InvocationTargetException ex = assertThrows(
                InvocationTargetException.class, () -> loadBossTiers.invoke(plugin.configManager(), cfg));

        assertInstanceOf(IllegalArgumentException.class, ex.getCause());
        String message = ex.getCause().getMessage();
        assertTrue(message.contains("alpha"), "message must name the tier key: " + message);
        assertTrue(message.contains("NOT_A_MATERIAL"), "message must name the bad material: " + message);
    }

    @Test
    void unknownEntityTypeCausesIaeNamingTierKey() throws Exception {
        YamlConfiguration cfg = new YamlConfiguration();
        setTier(cfg, "alpha", 1, "NOT_AN_ENTITY");

        Method loadBossTiers = ConfigManager.class.getDeclaredMethod("loadBossTiers", FileConfiguration.class);
        loadBossTiers.setAccessible(true);
        InvocationTargetException ex = assertThrows(
                InvocationTargetException.class, () -> loadBossTiers.invoke(plugin.configManager(), cfg));

        assertInstanceOf(IllegalArgumentException.class, ex.getCause());
        String message = ex.getCause().getMessage();
        assertTrue(message.contains("alpha"), "message must name the tier key: " + message);
        assertTrue(message.contains("NOT_AN_ENTITY"), "message must name the bad entity type: " + message);
    }

    @Test
    void invalidPdcKeyCharactersCauseLoadToFailKeepingPreviousConfiguration() {
        for (String badKey : new String[] {"Bad Key", "UPPER"}) {
            plugin.getConfig().set("boss-tiers.warden.revive-item.pdc-key", badKey);
            plugin.saveConfig();

            assertFalse(plugin.configManager().load(), "load must fail on pdc-key '" + badKey + "'");

            // Previously loaded configuration retained unchanged.
            assertEquals(EntityType.WARDEN, plugin.configManager().getTier(1).entityType());
        }
    }

    @Test
    void negativeCooldownSecondsAreClampedToZero() {
        plugin.getConfig().set("penalty.cooldown-seconds", -5);
        plugin.saveConfig();

        assertTrue(plugin.configManager().load(), "load must succeed for a negative cooldown-seconds (clamped)");
        assertEquals(0, plugin.configManager().getPenaltyConfig().getCooldownSeconds());
    }

    @Test
    void autoSaveMinutesBelowOneAreClampedToOne() {
        plugin.getConfig().set("data.auto-save-minutes", 0);
        plugin.saveConfig();

        assertTrue(plugin.configManager().load(), "load must succeed for auto-save-minutes 0 (clamped)");
        assertEquals(1, plugin.configManager().getAutoSaveMinutes());
    }

}
